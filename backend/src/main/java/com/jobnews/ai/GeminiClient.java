package com.jobnews.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * [전체 흐름에서의 위치] "AI 뉴스 구조화" 단계의 핵심 실행부입니다. Gemini를 **세 가지
 * 목적**으로 나눠서 호출합니다(저작권 리스크 완화를 위한 설계 — docs/troubleshooting.md
 * 참고). 1단계(analyzeGeneral)는 크롤링한 원문(메모리 상의 값, DB에 없음)을 읽고 일반
 * 요약을 만들고, 2단계(analyzeJobs)는 원문이 아니라 1단계가 만든 요약을 입력으로 받아
 * 직무별(IT전산/데이터분석/백엔드) 재해석을 만듭니다. 세 번째(analyzeDailyHighlight)는
 * 뉴스 1건이 아니라 "그날 중요도 높은 뉴스 여러 건의 요약 목록"을 입력으로 받아, 그
 * 뉴스들을 관통하는 공통 흐름을 한 문장으로 뽑아내는 별도 기능("오늘 한 줄 요약")입니다.
 * 세 경우 모두 "원문/요약 문장을 그대로 옮기지 말고 완전히 새로 쓰라"는 지시를 프롬프트에
 * 명시해서, 표절처럼 보일 수 있는 문장 재사용을 막습니다.
 */
@Component
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    // LLM은 응답을 만드는 데 시간이 걸릴 수 있어서, 단순 HTTP 요청(RSS 10초)보다
    // 넉넉하게 30초로 잡았습니다.
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final WebClient webClient;
    private final GeminiProperties geminiProperties;
    private final AiTaxonomyProperties taxonomyProperties;
    private final ObjectMapper objectMapper;

    public GeminiClient(WebClient webClient,
                         GeminiProperties geminiProperties,
                         AiTaxonomyProperties taxonomyProperties,
                         ObjectMapper objectMapper) {
        this.webClient = webClient;
        this.geminiProperties = geminiProperties;
        this.taxonomyProperties = taxonomyProperties;
        this.objectMapper = objectMapper;
    }

    /**
     * [1단계] [무엇을 받아서] 기사 제목과, 방금 크롤링해서 얻은 원문(메모리 상의 문자열 —
     *              이 메서드가 끝나면 호출한 쪽에서 더 이상 참조하지 않는 이상 버려짐)을 받습니다.
     * [무엇을 하고] 원문을 사실관계 중심으로 완전히 새로운 문장으로 요약하고, 관련 산업과
     *              중요도 점수를 함께 요청합니다.
     * [무엇을 돌려주는지] GeneralAnalysisResult. 실패하면 AiStructureException을 던집니다.
     */
    public GeneralAnalysisResult analyzeGeneral(String title, String rawText) {
        String systemPrompt = buildGeneralSystemPrompt();
        String userPrompt = buildGeneralUserPrompt(title, rawText);
        JsonNode parsed = call(systemPrompt, userPrompt);

        String summary = parsed.path("summary").asString();
        int importanceScore = clampImportanceScore(parsed.path("importance_score").asInt());
        String importanceReason = parsed.path("importance_reason").asString();
        List<String> industries = extractValidIndustries(parsed.path("industries"));

        return new GeneralAnalysisResult(summary, importanceScore, importanceReason, industries);
    }

    /**
     * [2단계] [무엇을 받아서] 1단계에서 만든 일반 요약(원문이 아님)을 받습니다.
     * [무엇을 하고] 이 요약을 IT전산/데이터분석/백엔드 3개 직무 관점에서 재해석합니다.
     *              입력이 원문이 아니라 짧은 요약이라, 1단계보다 훨씬 적은 토큰으로 처리됩니다.
     * [무엇을 돌려주는지] 직무 3개 각각의 JobAnalysisResult 목록. 정해진 3개 직무 키가
     *              응답에 전부 없으면 실패로 처리합니다(요구사항: "직무별 분석은 3개
     *              각각 생성"이 DB 제약과 화면 설계의 전제이기 때문입니다).
     */
    public List<JobAnalysisResult> analyzeJobs(String generalSummary) {
        String systemPrompt = buildJobsSystemPrompt();
        String userPrompt = "다음은 어떤 뉴스에 대한 일반 요약입니다(원문이 아닙니다):\n\n" + generalSummary;
        JsonNode parsed = call(systemPrompt, userPrompt);

        return extractJobs(parsed.path("jobs"));
    }

    /**
     * [3단계·별도 기능] [무엇을 받아서] 그날 importance_score가 기준 이상인 뉴스들의
     *              1단계 일반 요약(news_analysis.summary) 목록을 받습니다. 원문이 아니라
     *              이미 한 번 정확성 검증을 거친 요약들이 재료입니다.
     * [무엇을 하고] 이 요약들을 관통하는 공통된 흐름/변화가 있는지 LLM에게 찾게 합니다.
     *              개별 뉴스 나열이 아니라 진짜 흐름을 찾도록 강하게 지시하고, 뚜렷한
     *              흐름이 없으면 억지로 엮지 말고 정직하게 그렇다고 답하도록 허용합니다
     *              (DailyHighlightService가 재료가 너무 적을 때는 아예 이 메서드를
     *              호출하지 않으므로, 여기 들어오는 시점엔 이미 최소 건수 이상입니다).
     * [무엇을 돌려주는지] 한 문장(headline) 문자열. 실패하면 AiStructureException을 던집니다.
     */
    public String analyzeDailyHighlight(List<String> summaries) {
        String systemPrompt = buildDailyHighlightSystemPrompt();
        String userPrompt = buildDailyHighlightUserPrompt(summaries);
        JsonNode parsed = call(systemPrompt, userPrompt);

        return parsed.path("headline").asString();
    }

    // [무엇을 받아서] 시스템 프롬프트와 사용자 프롬프트를 받습니다.
    // [무엇을 하고] Gemini의 OpenAI 호환 Chat Completions API를 호출하고, 겹JSON 구조(choices[0].message.content
    // 안에 우리가 요청한 JSON 문자열이 또 들어있는 Gemini 표준 응답 형식)를 한 번 풀어서
    // 실제 응답 JSON 노드를 돌려줍니다. analyzeGeneral/analyzeJobs 둘 다 이 공통 로직을 씁니다.
    // [try/catch 의도] 네트워크 오류, Gemini 오류 응답, JSON 파싱 실패 등 원인이 무엇이든
    // AiStructureException 하나로 통일해서, 호출하는 쪽이 재시도 여부만 판단하면 되게 합니다.
    private JsonNode call(String systemPrompt, String userPrompt) {
        // 키가 없으면 외부 요청 전에 중단해 불필요한 401·재시도를 피합니다.
        if (geminiProperties.getApiKey() == null || geminiProperties.getApiKey().isBlank()) {
            throw new AiStructureException("GEMINI_API_KEY를 설정해 주세요.");
        }
        try {
            Map<String, Object> systemMessage = Map.of("role", "system", "content", systemPrompt);
            Map<String, Object> userMessage = Map.of("role", "user", "content", userPrompt);
            Map<String, Object> requestBody = Map.of(
                    "model", geminiProperties.getModel(),
                    "messages", List.of(systemMessage, userMessage),
                    "response_format", Map.of("type", "json_object")
            );

            String responseBody = webClient.post()
                    .uri(geminiProperties.getBaseUrl() + "/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + geminiProperties.getApiKey())
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(TIMEOUT);

            JsonNode root = objectMapper.readTree(responseBody);
            String content = root.path("choices").get(0).path("message").path("content").asString();
            return objectMapper.readTree(content);
        } catch (AiStructureException e) {
            throw e;
        } catch (Exception e) {
            throw new AiStructureException("Failed to call Gemini", e);
        }
    }

    // [무엇을 받아서] 입력값 없음.
    // [무엇을 하고] 1단계(일반 요약) 시스템 프롬프트를 만듭니다. 산업 목록은
    //              AiTaxonomyProperties(즉 application.yml)에서 읽어와 그대로 끼워 넣습니다.
    //              "원문 문장을 그대로 옮기지 말 것"을 명시적으로 지시하는 것이 핵심입니다
    //              (저작권 리스크 완화 — 원문 표현을 답습한 요약은 표절 시비가 될 수 있음).
    //              ⚠️ summary를 "핵심 사실과 수치 / 배경·원인 / 맥락·시사점" 3단 구조로
    //              요구하도록 재설계했습니다 — 예전엔 수치 나열에 그쳐서(예: "수출액이
    //              552억 달러로 56% 증가") 2단계(직무별 재해석)가 참고할 재료가 부족했기
    //              때문입니다. 배경/맥락까지 담아야 2단계가 "왜 이게 이 직무에 중요한지"를
    //              뽑아낼 재료가 생깁니다.
    //              ⚠️ 그런데 길이를 억지로 늘리려는 지시("시사점이 없어도 최소 1문장은
    //              써라")가 오히려 사실 오류(주체 바꿔치기)와 할루시네이션(원문에 없는
    //              전망을 그럴듯하게 지어냄)을 유발한다는 것을 QA 조회(GET /api/review/summaries)로
    //              직접 확인했습니다. 그래서 "정확성 규칙"을 길이 목표보다 항상 우선하도록
    //              프롬프트 구조를 바꿨습니다 — 시사점이 원문에 없으면 억지로 채우지 않고
    //              짧게 끝내는 것을 허용합니다(길이보다 정확성이 중요하다는 판단).
    // [무엇을 돌려주는지] 1단계 시스템 프롬프트 문자열.
    private String buildGeneralSystemPrompt() {
        String industryList = String.join(", ", taxonomyProperties.getIndustries());

        return """
                당신은 뉴스 기사를 사실관계 중심으로 요약하는 전문 에디터입니다.
                주어진 뉴스 원문을 읽고, 반드시 아래 JSON 형식으로만 응답하세요. 다른 설명은 붙이지 마세요.

                {
                  "summary": "아래 3가지 요소를 자연스럽게 이어붙인 4~6문장(약 400~600자) 요약",
                  "importance_score": "이 뉴스가 IT전산/데이터분석/백엔드 취준생에게 얼마나 중요한지 1~10 사이 정수",
                  "importance_reason": "위 점수를 그렇게 매긴 이유를 1~2문장으로",
                  "industries": ["관련 산업들 (아래 산업 목록 중에서만 선택, 관련 있는 것만 포함, 없으면 빈 배열)"]
                }

                summary는 아래 3가지 요소를 이 순서대로 담되, 아래에 명시된 "정확성 규칙"을
                절대 어기지 않는 선에서 각 요소별 최소 글자수를 최대한 채우세요(3개 합쳐
                목표 420자 이상, 총 4~6문장). 정확성 규칙과 최소 글자수가 충돌하면 정확성이
                항상 우선입니다 — 채울 내용이 없으면 짧게 쓰는 것이 지어내는 것보다 낫습니다.
                1. 핵심 사실과 수치 (목표 120자): 기사에서 가장 중요한 사실과 구체적인 수치
                2. 배경/원인 (목표 150자): 그 사실이나 수치가 왜 나왔는지, 원문에 나온 설명을 사실
                중심으로 재구성. 원인이 여러 개라면 하나로 뭉뚱그리지 말고 풀어서 서술하세요.
                3. 맥락/시사점 (목표 150자): 이 흐름이 산업/시장/관련 종사자들에게 어떤 의미를 갖는지.
                원문에 이 내용이 실제로 나와 있을 때만 재구성해서 쓰세요. 원문에 시사점·전망·파급효과에
                대한 언급이 없다면, 절대로 지어내지 말고 대신 원문에 실제로 나온 다른 세부사실
                (예: 향후 일정, 추가 조치 계획, 관계자 반응 등)로 채우세요. 그래도 채울 내용이
                원문에 없다면 이 요소는 짧게 끝내도 됩니다.

                산업 목록(이 안에서만 골라야 함): %s

                importance_score 기준 — 반드시 아래 기준만 사용하세요. 뉴스 자체의 사회적 파장·화제성·
                인명 피해 규모·충격도는 절대 점수에 반영하지 마세요. 오직 "이 뉴스가 IT전산/데이터분석/
                백엔드 3개 직무 또는 위 산업 목록과 얼마나 직접적으로 연관되는가"만 봅니다.
                - 1~2점: 3개 직무(IT전산/데이터분석/백엔드)나 산업 목록 어디와도 명확한 연결고리가
                없는 뉴스. 사건·사고, 재해, 연예, 스포츠, 날씨, 부고/인사 등은 아무리 사회적으로
                중요하거나 충격적이어도 무조건 이 구간입니다.
                - 3점: 산업 목록의 산업 중 하나와 아주 약하게(스치듯) 관련은 있지만, 3개 직무의
                업무나 역량과는 직접 연결되지 않는 뉴스.
                - 4~6점: 산업 목록의 산업 동향이나 기술 트렌드를 보여주면서, 3개 직무 중 하나
                이상과 간접적으로 연결되는 뉴스(예: 그 산업에서 이런 기술/시스템이 쓰인다는
                정도의 연결).
                - 7~10점: 3개 직무의 구체적인 채용 동향, 필요 기술 스택, 직무 역량 요구사항과
                직접 연결되는 뉴스(예: 해당 직무 채용 확대, 특정 기술 도입/전환, 관련 프로젝트 발주 등).

                [정확성 규칙 — 아래 두 가지는 길이나 다른 어떤 지시보다도 우선합니다]

                규칙 A (주체를 바꾸거나 일반화하지 말 것): 어떤 사실이나 발언을 "누가" 했는지
                (지자체명·기관명·인명·기업명 등 고유명사)는 원문과 정확히 동일하게 유지하세요.
                "전주시"를 "정부"나 "지자체"로, 특정 기업명을 "업계"로 바꾸는 것처럼 더 상위/유사한
                개념으로 일반화하거나 치환하는 것은 금지입니다. 원문에 명시된 주체를 요약에서도
                똑같은 이름으로 그대로 사용하세요.

                규칙 B (없는 내용을 추측해서 덧붙이지 말 것): 원문에 명시적으로 나오지 않은 전망,
                예측, 파급효과, 시사점을 그럴듯하게 만들어서 추가하지 마세요("~에 영향을 미칠
                가능성이 있다", "~로 이어질 것으로 보인다" 같은 문장을 원문 근거 없이 새로 쓰는 것
                금지). summary에 들어가는 모든 문장은 원문에 실제로 나온 사실을 재구성한 것이어야
                하며, 원문에 없는 내용을 새로 만들어내면 안 됩니다.

                자체 점검: 답변을 작성한 뒤, 다음 세 가지를 스스로 확인하세요.
                (1) summary에 등장하는 모든 주체(누가 했는지)가 원문의 주체와 정확히 일치하는가?
                (2) summary의 모든 문장이 원문에 실제로 있는 내용에 근거하고 있으며, 원문에 없는
                추측이나 전망을 덧붙이지 않았는가?
                (3) importance_score를 매길 때 뉴스의 사회적 중요도·화제성이 아니라 3개 직무/산업
                목록과의 직접적 연관성만 기준으로 삼았는가? 산업 목록과 무관한 사건·사고·화제성
                뉴스인데도 "중요해 보인다"는 이유로 점수를 높게 주지 않았는가?
                셋 중 하나라도 어긋난다면, 최종 답변을 보내기 전에 그 부분을 수정하세요.

                중요: summary 길이를 채우는 것은 "원문을 더 많이 베끼라"는 뜻도, "없는 내용을
                추측해서 채우라"는 뜻도 아닙니다. 원문의 문장 구조, 어순, 표현은 그대로 옮기면
                안 되지만(완전히 새로운 문장으로 재구성), 담기는 내용 자체는 항상 원문에 실제로
                있는 사실이어야 합니다. 원문을 요약하는 게 아니라 원문이 전하는 사실을 당신의
                언어로 재구성한다고 생각하세요 — 새로운 사실을 만들어내는 것이 아닙니다.
                """.formatted(industryList);
    }

    // [무엇을 받아서] 기사 제목과, 길이를 자른 원문을 받습니다.
    // [무엇을 하고] maxInputChars(기본 1500자)로 원문을 자릅니다 — 원문이 길어질수록
    //              Gemini API 비용이 커지기 때문입니다(비용 관리). 원문은 이 메서드
    //              호출 이후 더 이상 참조되지 않으면 곧바로 가비지 컬렉션 대상이 됩니다.
    // [무엇을 돌려주는지] 1단계 사용자 프롬프트 문자열.
    private String buildGeneralUserPrompt(String title, String rawText) {
        String text = rawText == null ? "" : rawText;
        int limit = geminiProperties.getMaxInputChars();
        String truncated = text.length() > limit ? text.substring(0, limit) : text;

        return "제목: " + title + "\n\n원문: " + truncated;
    }

    // [무엇을 받아서] 입력값 없음.
    // [무엇을 하고] 2단계(직무별 재해석) 시스템 프롬프트를 만듭니다. 여기도 "요약 문장을
    //              그대로 옮기지 말 것"을 명시합니다 — 1단계 요약을 그대로 복사해 붙이는
    //              식으로 재해석하면 의미가 없기 때문입니다.
    // [무엇을 돌려주는지] 2단계 시스템 프롬프트 문자열.
    private String buildJobsSystemPrompt() {
        String jobList = String.join(", ", taxonomyProperties.getJobs());

        StringBuilder jobKeysExample = new StringBuilder();
        for (String job : taxonomyProperties.getJobs()) {
            jobKeysExample.append("    \"").append(job)
                    .append("\": {\"importance_score\": 0, \"why_it_matters\": \"...\", \"key_skills\": \"...\"},\n");
        }

        return """
                당신은 IT 직무 취업 준비생을 위한 뉴스 분석가입니다.
                사용자가 보내는 내용은 어떤 뉴스에 대한 일반 요약입니다(뉴스 원문이 아닙니다).
                이 요약을 읽고, 반드시 아래 JSON 형식으로만 응답하세요. 다른 설명은 붙이지 마세요.

                {
                  "jobs": {
                %s  }
                }

                직무 목록(반드시 아래 %d개 키를 jobs 안에 전부 포함해야 함): %s

                [작성 순서 — 반드시 이 순서를 지킬 것] 각 직무마다, importance_score를 먼저 아래
                기준으로 엄격하게 정한 다음에 why_it_matters/key_skills를 쓰세요. "무슨 텍스트를
                쓸지"를 먼저 고민하고 나서 점수를 끼워 맞추면 안 됩니다 — 순서가 바뀌면 "텍스트를
                그럴듯하게 채웠으니 점수도 높여야 할 것 같다"는 착각이 생기기 쉽습니다.

                importance_score(1~10) 기준 — 오직 이것만 사용하세요. 뉴스 자체의 사회적 파장·화제성·
                인명 피해 규모·충격도는 절대 점수에 반영하지 마세요. 오직 "이 뉴스가 [그 직무]의
                업무/채용과 얼마나 직접적으로 연관되는가"만 봅니다.
                - 1~2점: [그 직무]의 업무나 채용과 명확한 연결고리가 없는 뉴스. 사건·사고, 재해, 질병·
                건강, 연예, 스포츠, 날씨, 부고/인사, 정치 지지율/여론조사 등은 아무리 사회적으로
                중요하거나 화제가 되어도 무조건 이 구간입니다. 억지로 기술적 연결고리를 찾아내려 하지
                마세요(예: "질병 기사니까 의료 데이터를 다루는 데이터분석과 관련 있다"처럼 견강부회하지
                말 것 — 뉴스 자체가 기술/채용/산업 이야기가 아니면 관련 없는 것입니다).
                - 3점: 넓은 IT 생태계와는 스치듯 관련 있지만 [그 직무]의 업무와 직접 연결되지 않는 뉴스.
                - 4~6점: [그 직무]와 간접적으로 연결되는 뉴스(예: 관련 산업/기술 트렌드를 보여주지만
                이 직무의 실무와 바로 이어지지는 않는 정도).
                - 7~10점: [그 직무]의 구체적인 채용 동향, 필요 기술 스택, 직무 역량 요구사항과 직접
                연결되는 뉴스(예: 이 직무 채용 확대, 이 직무가 쓰는 기술의 도입/전환, 관련 프로젝트 발주 등).

                [중요 원칙] 이 점수는 %d개 직무 중 "상대적으로 어느 직무가 제일 관련 있는지"를 비교해서
                매기는 게 아닙니다. 각 직무의 importance_score는 오직 그 직무 자체의 업무·채용 관련성만
                독립적으로 판단해서 매기세요. 예를 들어 세 직무 모두 이 뉴스와 관련이 약하다면, 그중
                제일 나아 보이는 직무에 억지로 높은 점수를 주지 말고 셋 다 낮게 매기세요. 반대로 여러
                직무가 실제로 다 강하게 관련 있다면 여러 직무에 다 높은 점수를 줘도 됩니다.

                importance_score를 다 정한 뒤에 why_it_matters/key_skills를 쓰세요. why_it_matters는
                "이 요약이 그 직무 취준생에게 왜 중요한지"를 2~3문장으로, key_skills는 관련해 도움이
                될 역량/기술 키워드를 콤마로 구분해서 작성하세요. 이미 정한 점수가 낮다면(1~3점) 그에
                맞게 "관련성이 낮다/약하다"는 취지로 짧게 쓰고, 없는 관련성을 억지로 지어내 장황하게
                쓰지 마세요 — 반대로 점수가 높다면 그 근거를 구체적으로 쓰세요. 빈 값으로 두지는
                마세요.

                자체 점검: 답변을 작성한 뒤, 각 직무의 importance_score에 대해 다음을 스스로 확인하세요.
                (1) 이 점수가 뉴스의 사회적 중요도가 아니라 그 직무 자체의 업무/채용 관련성만 기준으로
                매겨졌는가? (2) 다른 직무와 비교한 상대평가가 아니라 그 직무 하나만 놓고 독립적으로
                판단했는가? (3) why_it_matters의 서술 분량이나 그럴듯함 때문에 점수를 관대하게 주지
                않았는가 — 실제 연관성이 약하면 1~2점인가? 하나라도 어긋난다면 최종 답변을 보내기 전에
                점수부터 다시 수정하세요.

                중요: 입력으로 받은 요약 문장을 그대로 옮겨 적지 마세요. 그 안의 사실관계를 바탕으로
                각 직무 관점에서 완전히 새로운 문장으로 재해석해서 작성하세요.
                """.formatted(jobKeysExample, taxonomyProperties.getJobs().size(), jobList,
                taxonomyProperties.getJobs().size());
    }

    // [무엇을 받아서] 입력값 없음.
    // [무엇을 하고] 3단계("오늘 한 줄 요약") 시스템 프롬프트를 만듭니다. 핵심은 (1) 개별
    //              뉴스 나열이 아니라 여러 뉴스를 관통하는 흐름/변화를 찾으라는 지시,
    //              (2) buildGeneralSystemPrompt의 "규칙 B"와 같은 강도로 "요약에 실제로
    //              나온 내용에만 근거하고 없는 내용을 추측하지 말라"는 지시(할루시네이션
    //              방지 — 8번 항목 트러블슈팅에서 검증된 방식 재사용), (3) 뚜렷한 흐름이
    //              없으면 억지로 엮지 말고 정직하게 그렇다고 답해도 된다는 명시적 허용입니다.
    // [무엇을 돌려주는지] 3단계 시스템 프롬프트 문자열.
    private String buildDailyHighlightSystemPrompt() {
        return """
                당신은 여러 뉴스 요약을 함께 읽고 그 사이의 공통된 흐름이나 변화를 짚어내는
                애널리스트입니다. 반드시 아래 JSON 형식으로만 응답하세요. 다른 설명은 붙이지 마세요.

                {
                  "headline": "한 문장(약 40~80자)"
                }

                [규칙 — 반드시 지킬 것]
                1. 개별 뉴스를 "A는 ~였고, B는 ~였다"처럼 나열하지 마세요. 여러 뉴스를 관통하는
                더 큰 흐름이나 변화를 찾아야 합니다(예: "여러 산업에서 AI 투자가 동시다발적으로
                확대되는 흐름", "금리·환율 관련 불확실성이 커지는 흐름").
                2. 아래에 주어지는 요약들에 실제로 나타난 내용에만 근거하세요. 요약에 없는 사실,
                전망, 예측을 추측해서 덧붙이지 마세요.
                3. 요약들을 읽어봐도 뚜렷한 공통 흐름이 없다면, 억지로 하나로 엮지 말고 그 사실
                그대로 정직하게 답하세요(예: "오늘은 특정 흐름 없이 다양한 이슈가 분산됨"). 없는
                연결고리를 지어내는 것보다 정직하게 "흐름 없음"이라고 답하는 것이 낫습니다.

                자체 점검: 답변을 작성한 뒤, 다음 세 가지를 스스로 확인하세요.
                (1) 이 문장이 아래 요약들에 실제로 나온 내용에만 근거하는가?
                (2) 요약에 없는 추측이나 전망을 덧붙이지 않았는가?
                (3) 여러 뉴스를 나열한 것이 아니라 진짜 공통된 흐름/변화를 짚었는가(또는 흐름이
                없다는 사실을 정직하게 답했는가)?
                셋 중 하나라도 어긋난다면, 최종 답변을 보내기 전에 그 부분을 수정하세요.
                """;
    }

    // [무엇을 받아서] 그날 기준 점수 이상인 뉴스들의 일반 요약 목록을 받습니다.
    // [무엇을 하고] 각 요약에 번호를 매겨 하나의 사용자 프롬프트 문자열로 합칩니다.
    // [무엇을 돌려주는지] 3단계 사용자 프롬프트 문자열.
    private String buildDailyHighlightUserPrompt(List<String> summaries) {
        StringBuilder sb = new StringBuilder("오늘의 주요 뉴스 요약들:\n\n");
        for (int i = 0; i < summaries.size(); i++) {
            sb.append(i + 1).append(". ").append(summaries.get(i)).append("\n\n");
        }
        return sb.toString();
    }

    private int clampImportanceScore(int rawScore) {
        return Math.max(1, Math.min(10, rawScore));
    }

    private List<String> extractValidIndustries(JsonNode industriesNode) {
        List<String> allowed = taxonomyProperties.getIndustries();
        List<String> result = new ArrayList<>();

        for (JsonNode node : industriesNode) {
            String industry = node.asString();
            // if: AI가 정해진 8개 목록에 없는 값을 만들어냈다면(할루시네이션), 저장하지 않고
            // 걸러냅니다. news_industry.industry는 화면에서 필터로도 쓰일 값이라, 정해진
            // 값이 아니면 오히려 나중에 혼란을 줄 수 있기 때문입니다.
            if (allowed.contains(industry)) {
                result.add(industry);
            } else {
                log.warn("Dropped unexpected industry from AI response: {}", industry);
            }
        }
        return result;
    }

    private List<JobAnalysisResult> extractJobs(JsonNode jobsNode) {
        List<JobAnalysisResult> result = new ArrayList<>();

        for (String job : taxonomyProperties.getJobs()) {
            JsonNode jobNode = jobsNode.path(job);
            // if: 정해진 직무 3개 중 하나라도 응답에 없으면, 이 응답 전체를 실패로 봅니다.
            // 부분적으로만 있는 결과를 어설프게 저장하는 대신, 재시도해서 3개가 온전히
            // 갖춰진 응답을 다시 받는 편이 데이터 일관성 면에서 안전합니다.
            if (jobNode.isMissingNode()) {
                throw new AiStructureException("Gemini response is missing job analysis for: " + job);
            }
            String whyItMatters = jobNode.path("why_it_matters").asString();
            String keySkills = jobNode.path("key_skills").asString();
            int jobImportanceScore = clampImportanceScore(jobNode.path("importance_score").asInt());
            result.add(new JobAnalysisResult(job, whyItMatters, keySkills, jobImportanceScore));
        }
        return result;
    }
}
