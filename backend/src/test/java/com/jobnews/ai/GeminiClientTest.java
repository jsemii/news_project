package com.jobnews.ai;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** AI 요약 요청 단계의 Gemini 연결을 가짜 HTTP 응답으로 검증합니다.
 * 실제 Gemini 호출이나 DB 연결 없이 주소·인증·응답 파싱을 확인합니다.
 * API 키가 없을 때 외부 요청을 하지 않는 것도 보장합니다.
 */
class GeminiClientTest {
    // 입력은 없으며 테스트용 Gemini 설정을 반환합니다. 실제 키를 읽지 않습니다.
    private GeminiProperties properties() {
        GeminiProperties props = new GeminiProperties();
        props.setApiKey("test-key");
        props.setBaseUrl("https://generativelanguage.googleapis.com/v1beta/openai");
        props.setModel("gemini-2.5-flash");
        return props;
    }

    // 가짜 Gemini 응답에서 오늘의 한 줄 요약을 추출하는지 확인합니다.
    @Test
    void callsGeminiCompatibilityEndpointAndParsesJson() {
        WebClient web = WebClient.builder().exchangeFunction(request -> {
            assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", request.url().toString());
            assertEquals("Bearer test-key", request.headers().getFirst("Authorization"));
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .body("{\"choices\":[{\"message\":{\"content\":\"{\\\"headline\\\":\\\"테스트 요약\\\"}\"}}]}")
                .build());
        }).build();
        GeminiClient client = new GeminiClient(web, properties(), new AiTaxonomyProperties(), new ObjectMapper());
        assertEquals("테스트 요약", client.analyzeDailyHighlight(List.of("뉴스 요약")));
    }

    // 키가 비어 있으면 가짜 HTTP 함수에도 도달하지 않고 설정 오류를 반환해야 합니다.
    @Test
    void missingKeyFailsBeforeHttpCall() {
        GeminiProperties props = properties();
        props.setApiKey("");
        WebClient web = WebClient.builder().exchangeFunction(request -> {
            fail("키가 없으면 HTTP 요청을 보내면 안 됩니다.");
            return Mono.empty();
        }).build();
        GeminiClient client = new GeminiClient(web, props, new AiTaxonomyProperties(), new ObjectMapper());
        assertThrows(AiStructureException.class, () -> client.analyzeDailyHighlight(List.of("뉴스 요약")));
    }
}
