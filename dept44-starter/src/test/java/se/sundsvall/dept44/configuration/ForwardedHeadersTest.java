package se.sundsvall.dept44.configuration;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.http.MediaType.TEXT_PLAIN_VALUE;

/**
 * The X-Forwarded-* headers a gateway sends, as dept44's default forwarded header strategy applies them to the URL the
 * service sees.
 */
@SpringBootTest(classes = ForwardedHeadersTest.TestApplication.class, webEnvironment = RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("junit")
class ForwardedHeadersTest {

	@Autowired
	private WebTestClient webTestClient;

	@Test
	void forwardedHostAndProtoMakeTheRequestUrl() {
		webTestClient.get().uri("/forwarded/url")
			.header("X-Forwarded-Host", "api.example.se")
			.header("X-Forwarded-Proto", "https")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("https://api.example.se/forwarded/url");
	}

	@Test
	void forwardedPrefixIsLeftOut() {
		// Spring Boot 4.2 leaves out X-Forwarded-Prefix unless server.request.header.forwarded.use-prefix is true
		webTestClient.get().uri("/forwarded/url")
			.header("X-Forwarded-Host", "api.example.se")
			.header("X-Forwarded-Proto", "https")
			.header("X-Forwarded-Prefix", "/prefix")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("https://api.example.se/forwarded/url");
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	static class TestApplication {

		@Bean
		ForwardedController forwardedController() {
			return new ForwardedController();
		}
	}

	@RestController
	static class ForwardedController {

		@GetMapping(path = "/forwarded/url", produces = TEXT_PLAIN_VALUE)
		String url(final HttpServletRequest request) {
			return request.getRequestURL().toString();
		}
	}
}
