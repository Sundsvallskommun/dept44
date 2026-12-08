package se.sundsvall.dept44.configuration;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import se.sundsvall.dept44.problem.Problem;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.OK;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON;
import static org.springframework.http.MediaType.MULTIPART_FORM_DATA;
import static org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE;
import static org.springframework.http.MediaType.TEXT_PLAIN_VALUE;
import static se.sundsvall.dept44.configuration.Constants.APPLICATION_YAML;
import static se.sundsvall.dept44.configuration.Constants.APPLICATION_YML;

/**
 * The YAML converter as a running server and the auto-configured clients use it: content negotiation picks it for both
 * YAML media types, also on a handler without {@code produces}, while a client never uses it for a multipart file part.
 */
@SpringBootTest(classes = YamlMessageConverterTest.TestApplication.class, webEnvironment = RANDOM_PORT)
@AutoConfigureWebTestClient
@AutoConfigureTestRestTemplate
@ActiveProfiles("junit")
class YamlMessageConverterTest {

	private static final byte[] FILE_CONTENT = "file content, not YAML".getBytes(UTF_8);

	@Autowired
	private WebTestClient webTestClient;

	@Autowired
	private TestRestTemplate restTemplate;

	@Test
	void ymlIsWrittenByHandlerWithoutProduces() {
		final var body = getPet(APPLICATION_YML);

		assertThat(body).isEqualTo("---\nname: \"Fido\"\n");
	}

	@Test
	void yamlIsWrittenByHandlerWithoutProduces() {
		final var body = getPet(APPLICATION_YAML);

		assertThat(body).isEqualTo("---\nname: \"Fido\"\n");
	}

	@Test
	void jsonIsWrittenWhenAnyTypeIsAccepted() {
		final var body = getPet(MediaType.ALL);

		// Jackson indents with the platform's line separator
		assertThat(body).isEqualToNormalizingNewlines("{\n  \"name\" : \"Fido\"\n}");
	}

	@Test
	void problemIsWrittenAsProblemJsonWhenYmlIsAccepted() {
		webTestClient.get().uri("/yaml/problem")
			.accept(APPLICATION_YML)
			.exchange()
			.expectStatus().isEqualTo(NOT_FOUND)
			.expectHeader().contentTypeCompatibleWith(APPLICATION_PROBLEM_JSON);
	}

	@Test
	void multipartFilePartIsSentAsItsBytes() {
		final var parts = new LinkedMultiValueMap<String, Object>();
		parts.add("file", new ByteArrayResource(FILE_CONTENT) {
			@Override
			public String getFilename() {
				return "file.txt";
			}
		});
		final var headers = new HttpHeaders();
		headers.setContentType(MULTIPART_FORM_DATA);

		final var response = restTemplate.postForEntity("/yaml/upload", new HttpEntity<>(parts, headers), String.class);

		assertThat(response.getStatusCode()).isEqualTo(OK);
		assertThat(response.getBody()).isEqualTo(new String(FILE_CONTENT, UTF_8));
	}

	private String getPet(final MediaType accept) {
		return webTestClient.get().uri("/yaml/pet")
			.accept(accept)
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentTypeCompatibleWith(accept.isConcrete() ? accept : APPLICATION_JSON)
			.expectBody(String.class)
			.returnResult()
			.getResponseBody();
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	static class TestApplication {

		@Bean
		YamlController yamlController() {
			return new YamlController();
		}
	}

	record Pet(String name, String nickname) {
	}

	@RestController
	static class YamlController {

		@GetMapping("/yaml/pet")
		Pet pet() {
			return new Pet("Fido", null);
		}

		@GetMapping("/yaml/problem")
		Pet problem() {
			throw Problem.valueOf(NOT_FOUND, "missing");
		}

		@PostMapping(path = "/yaml/upload", consumes = MULTIPART_FORM_DATA_VALUE, produces = TEXT_PLAIN_VALUE)
		String upload(@RequestPart("file") final MultipartFile file) throws IOException {
			return new String(file.getBytes(), UTF_8);
		}
	}
}
