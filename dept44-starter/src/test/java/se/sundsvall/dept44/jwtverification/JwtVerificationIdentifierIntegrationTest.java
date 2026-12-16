package se.sundsvall.dept44.jwtverification;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.HttpServletRequest;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import se.sundsvall.dept44.support.Identifier;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static java.time.temporal.ChronoUnit.MINUTES;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON;
import static org.springframework.http.MediaType.TEXT_PLAIN_VALUE;

/**
 * A running server with the whole dept44 filter chain, in front of a service that says who it takes the caller to be.
 * The "gateway" verifier is required of every request, as where a gateway signs what it forwards. The "person" verifier
 * is not: its JWT is issued for this service by an identity provider, and names the caller when it is sent. A request
 * without it is from a caller that still names itself in {@code X-Sent-By}.
 */
@SpringBootTest(classes = JwtVerificationIdentifierIntegrationTest.TestApplication.class, webEnvironment = RANDOM_PORT, properties = {
	"dept44.jwt-verification.enabled=true",
	"dept44.jwt-verification.verifiers.gateway.header-name=x-gateway-jwt",
	"dept44.jwt-verification.verifiers.person.header-name=x-person-jwt",
	"dept44.jwt-verification.verifiers.person.issuer=https://idp.example",
	"dept44.jwt-verification.verifiers.person.audiences[0]=this-service",
	"dept44.jwt-verification.verifiers.person.required=false",
	"dept44.jwt-verification.verifiers.person.identity.claim=preferred_username"
})
@AutoConfigureWebTestClient
@ActiveProfiles("junit")
class JwtVerificationIdentifierIntegrationTest {

	private static final String GATEWAY_HEADER = "x-gateway-jwt";
	private static final String PERSON_HEADER = "x-person-jwt";
	private static final String GATEWAY_KEY_ID = "gateway-key";
	private static final String IDP_KEY_ID = "idp-key";
	private static final String IDP = "https://idp.example";
	private static final String AUDIENCE = "this-service";
	private static final String CLAIM = "preferred_username";
	private static final KeyPair GATEWAY_KEY = generateKeyPair();
	private static final KeyPair IDP_KEY = generateKeyPair();
	private static final WireMockServer GATEWAY = new WireMockServer(options().dynamicPort());
	private static final WireMockServer IDENTITY_PROVIDER = new WireMockServer(options().dynamicPort());

	static {
		GATEWAY.start();
		GATEWAY.stubFor(get("/jwks").willReturn(okJson(jwks(GATEWAY_KEY, GATEWAY_KEY_ID))));
		IDENTITY_PROVIDER.start();
		IDENTITY_PROVIDER.stubFor(get("/keys").willReturn(okJson(jwks(IDP_KEY, IDP_KEY_ID))));
	}

	@Autowired
	private WebTestClient webTestClient;

	@DynamicPropertySource
	static void issuerProperties(final DynamicPropertyRegistry registry) {
		// Not "localhost": it can resolve to IPv6 first, where WireMock may not listen, which stalls the fetch of the keys
		registry.add("dept44.jwt-verification.verifiers.gateway.jwk-set-uris[0]", () -> "http://127.0.0.1:" + GATEWAY.port() + "/jwks");
		registry.add("dept44.jwt-verification.verifiers.person.jwk-set-uris[0]", () -> "http://127.0.0.1:" + IDENTITY_PROVIDER.port() + "/keys");
	}

	@AfterAll
	static void stopIssuers() {
		GATEWAY.stop();
		IDENTITY_PROVIDER.stop();
	}

	@Test
	void aVerifiedJwtNamesTheCaller() {
		caller(personJwt("joe01doe"), null)
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("joe01doe as AD_ACCOUNT, verified, forwarded for some-application");
	}

	@Test
	void theJwtGoesBeforeWhoTheCallerClaimsToBe() {
		caller(personJwt("joe01doe"), "someone-else; type=adAccount")
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("joe01doe as AD_ACCOUNT, verified, forwarded for some-application");
	}

	@Test
	void theNameIsTakenWithoutTheSpaceAroundIt() {
		caller(personJwt(" joe01doe "), null)
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("joe01doe as AD_ACCOUNT, verified, forwarded for some-application");
	}

	@Test
	void withoutTheJwtTheCallerIsWhoItClaimsToBeAndTheServiceCanTell() {
		caller(null, "someone-else; type=adAccount")
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("someone-else as AD_ACCOUNT, not verified, forwarded for some-application");
	}

	@Test
	void withoutEitherThereIsNoCaller() {
		caller(null, null)
			.expectStatus().isOk()
			.expectBody(String.class).isEqualTo("no one, not verified, forwarded for some-application");
	}

	/**
	 * The threads of the server are reused. A caller named for one request must not be there for a later request that
	 * names no one.
	 */
	@Test
	void theCallerOfOneRequestIsNotLeftForTheNext() {
		for (var i = 0; i < 20; i++) {
			caller(personJwt("joe01doe"), null)
				.expectStatus().isOk()
				.expectBody(String.class).isEqualTo("joe01doe as AD_ACCOUNT, verified, forwarded for some-application");
			caller(null, null)
				.expectStatus().isOk()
				.expectBody(String.class).isEqualTo("no one, not verified, forwarded for some-application");
		}
	}

	@Test
	void anExpiredJwtIsRejectedWhoeverTheCallerClaimsToBe() {
		final var expired = jwt(IDP_KEY, IDP_KEY_ID, Instant.now().minus(15, MINUTES), claims -> claims.issuer(IDP).audience(AUDIENCE).claim(CLAIM, "joe01doe"));

		assertRejected(caller(expired, "someone-else; type=adAccount"), "JWT is not valid");
	}

	@Test
	void aJwtIssuedForAnotherServiceIsRejected() {
		final var forAnotherService = jwt(IDP_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer(IDP).audience("another-service").claim(CLAIM, "joe01doe"));

		assertRejected(caller(forAnotherService, null), "JWT is not valid");
	}

	@Test
	void aJwtFromAnotherIssuerIsRejected() {
		final var fromAnotherIssuer = jwt(IDP_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer("https://another-idp.example").audience(AUDIENCE).claim(CLAIM, "joe01doe"));

		assertRejected(caller(fromAnotherIssuer, null), "JWT is not valid");
	}

	/**
	 * What the gateway signs names an application, never a person: its key must not be able to name the caller.
	 */
	@Test
	void aJwtSignedByTheGatewayDoesNotNameTheCaller() {
		final var signedByTheGateway = jwt(GATEWAY_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer(IDP).audience(AUDIENCE).claim(CLAIM, "joe01doe"));

		assertRejected(caller(signedByTheGateway, null), "JWT could not be verified");
	}

	@Test
	void aJwtThatNamesNoOneIsRejectedRatherThanLeavingTheCallerToItsClaim() {
		final var withoutTheClaim = jwt(IDP_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer(IDP).audience(AUDIENCE));

		assertRejected(caller(withoutTheClaim, "someone-else; type=adAccount"), "JWT is not valid")
			.jsonPath("$.detail").isEqualTo("The JWT in header 'x-person-jwt' does not name the caller: claim 'preferred_username' is missing, blank or not a string");
	}

	@Test
	void aJwtWhoseClaimIsAListIsRejectedRatherThanTurnedIntoAName() {
		final var withAList = jwt(IDP_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer(IDP).audience(AUDIENCE).claim(CLAIM, List.of("joe01doe", "jane11dane")));

		assertRejected(caller(withAList, null), "JWT is not valid")
			.jsonPath("$.detail").isEqualTo("The JWT in header 'x-person-jwt' does not name the caller: claim 'preferred_username' is missing, blank or not a string");
	}

	@Test
	void theRequiredVerifierIsStillRequiredOfACallerNamedByAJwt() {
		final var request = webTestClient.get().uri("/caller").header(PERSON_HEADER, personJwt("joe01doe"));

		assertRejected(request.exchange(), "Missing JWT")
			.jsonPath("$.detail").isEqualTo("Header 'x-gateway-jwt' is missing");
	}

	private WebTestClient.ResponseSpec caller(final String personJwt, final String sentBy) {
		final var request = webTestClient.get().uri("/caller").header(GATEWAY_HEADER, gatewayJwt());
		if (personJwt != null) {
			request.header(PERSON_HEADER, personJwt);
		}
		if (sentBy != null) {
			request.header(Identifier.HEADER_NAME, sentBy);
		}
		return request.exchange();
	}

	private static WebTestClient.BodyContentSpec assertRejected(final WebTestClient.ResponseSpec response, final String title) {
		return response
			.expectStatus().isUnauthorized()
			.expectHeader().contentTypeCompatibleWith(APPLICATION_PROBLEM_JSON)
			.expectBody()
			.jsonPath("$.status").isEqualTo(401)
			.jsonPath("$.title").isEqualTo(title);
	}

	private static String gatewayJwt() {
		return jwt(GATEWAY_KEY, GATEWAY_KEY_ID, inFifteenMinutes(), claims -> claims.issuer("https://gateway.example").subject("some-application"));
	}

	private static String personJwt(final String name) {
		return jwt(IDP_KEY, IDP_KEY_ID, inFifteenMinutes(), claims -> claims.issuer(IDP).audience(AUDIENCE).subject("f1b2c3d4").claim(CLAIM, name));
	}

	private static Instant inFifteenMinutes() {
		return Instant.now().plus(15, MINUTES);
	}

	private static String jwt(final KeyPair key, final String keyId, final Instant expiresAt, final Consumer<JWTClaimsSet.Builder> claims) {
		try {
			final var header = new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(keyId).build();
			final var builder = new JWTClaimsSet.Builder()
				.issueTime(Date.from(expiresAt.minus(15, MINUTES)))
				.expirationTime(Date.from(expiresAt));
			claims.accept(builder);
			final var jwt = new SignedJWT(header, builder.build());
			jwt.sign(new RSASSASigner((RSAPrivateKey) key.getPrivate()));
			return jwt.serialize();
		} catch (final Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String jwks(final KeyPair key, final String keyId) {
		return new JWKSet(new RSAKey.Builder((RSAPublicKey) key.getPublic()).keyID(keyId).build()).toString();
	}

	private static KeyPair generateKeyPair() {
		try {
			final var generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			return generator.generateKeyPair();
		} catch (final Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	static class TestApplication {

		@Bean
		CallerController callerController() {
			return new CallerController();
		}
	}

	/**
	 * Says what a service can know of a request that passed: who the caller is, whether that is verified or only what
	 * the caller says of itself, and which application the gateway forwarded the request for.
	 */
	@RestController
	static class CallerController {

		@GetMapping(path = "/caller", produces = TEXT_PLAIN_VALUE)
		String caller(final HttpServletRequest request) {
			final var identifier = Identifier.get();
			final var gateway = (Jwt) request.getAttribute(JwtVerificationFilter.jwtAttribute("gateway"));

			return "%s, %s, forwarded for %s".formatted(
				identifier == null ? "no one" : identifier.getValue() + " as " + identifier.getType(),
				Identifier.getVerified().isPresent() ? "verified" : "not verified",
				gateway == null ? "no application" : gateway.getSubject());
		}
	}
}
