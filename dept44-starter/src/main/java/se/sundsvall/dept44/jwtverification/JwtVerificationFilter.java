package se.sundsvall.dept44.jwtverification;

import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import se.sundsvall.dept44.jwtverification.JwtVerificationProperties.Identity;
import se.sundsvall.dept44.problem.Problem;
import se.sundsvall.dept44.support.Identifier;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;
import static org.springframework.util.StringUtils.hasText;

/**
 * Rejects a request unless every configured verifier accepts the JWT in its header: the signature must verify against
 * the verifier's keys, and the JWT must have an expiry that has not passed. A missing, invalid or expired JWT gives
 * 401; keys that can not be fetched, or can not be fetched again yet, give 503. A verifier that is not required lets a
 * request without its header through; a header that is present must verify.
 * <p>
 * Not verified are:
 * <ul>
 * <li>requests to the built-in exclusions (the index page, OpenAPI documents, Swagger UI and actuator), provided the
 * endpoint they are meant for really serves them;</li>
 * <li>paths the service excludes, for all verifiers or for one. They are matched on the path alone, so a pattern ending
 * in {@code /**} also exempts any controller whose path starts with a variable: list exact paths.</li>
 * </ul>
 * Nothing is put into the security context. What a service can read of a request that passed:
 * <ul>
 * <li>each verified JWT, as the request attribute {@link #jwtAttribute(String)} names for its verifier, e.g. to tell
 * which application a gateway forwarded the request for;</li>
 * <li>the caller, as the request's {@link Identifier}, when a verifier is configured to name it from a claim. It
 * replaces the one read from {@code X-Sent-By}, which any caller can write, and is marked as verified:
 * {@link Identifier#getVerified()} gives it, and gives nothing for a caller that is only claimed.</li>
 * </ul>
 */
public class JwtVerificationFilter extends OncePerRequestFilter {

	static final String TITLE_MISSING = "Missing JWT";
	static final String TITLE_INVALID = "JWT is not valid";
	static final String TITLE_UNVERIFIED = "JWT could not be verified";
	static final String DETAIL_MISSING = "Header '%s' is missing";
	static final String DETAIL_NAMES_NO_ONE = "The JWT in header '%s' does not name the caller: claim '%s' is missing, blank or not a string";
	static final String DETAIL_KEYS_UNAVAILABLE = "The keys to verify the JWT in header '%s' could not be fetched";
	static final String DETAIL_KEYS_RATE_LIMITED = "The keys to verify the JWT in header '%s' were fetched moments ago and can not be fetched again yet";

	private static final String JWT_ATTRIBUTE_PREFIX = "se.sundsvall.dept44.jwtverification.jwt.";

	/**
	 * Paths as the container resolved them, so not decoded again and without path parameters: decoding twice would turn
	 * "/%2561ctuator" into "/actuator".
	 */
	private static final PathContainer.Options PATH_OPTIONS = PathContainer.Options.create('/', false);

	private static final Logger LOGGER = LoggerFactory.getLogger(JwtVerificationFilter.class);

	private final List<PathPattern> builtInPaths;
	private final Predicate<HttpServletRequest> builtInEndpoint;
	private final List<PathPattern> excludedPaths;
	private final List<JwtVerifier> verifiers;
	private final JsonMapper jsonMapper;

	/**
	 * @param builtInPaths    the built-in exclusions
	 * @param builtInEndpoint tells whether a request matching a built-in exclusion is served by the endpoint it is meant
	 *                        for
	 * @param excludedPaths   paths the service excludes for all verifiers
	 * @param verifiers       the verifiers, all of which must pass, checked in this order
	 * @param jsonMapper      writes the problem response
	 */
	public JwtVerificationFilter(final List<PathPattern> builtInPaths, final Predicate<HttpServletRequest> builtInEndpoint, final List<PathPattern> excludedPaths,
		final List<JwtVerifier> verifiers, final JsonMapper jsonMapper) {
		this.builtInPaths = List.copyOf(builtInPaths);
		this.builtInEndpoint = builtInEndpoint;
		this.excludedPaths = List.copyOf(excludedPaths);
		this.verifiers = List.copyOf(verifiers);
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param  verifierName a verifier's name in configuration
	 * @return              the request attribute that holds the {@link Jwt} the verifier verified, absent if it verified
	 *                      none for the request
	 */
	public static String jwtAttribute(final String verifierName) {
		return JWT_ATTRIBUTE_PREFIX + verifierName;
	}

	@Override
	protected void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain) throws ServletException, IOException {
		final var verified = new ArrayList<Verified>();
		final var path = path(request);
		if (!isExcluded(path, request)) {
			for (final var verifier : verifiers) {
				if (verifier.excludes(path)) {
					continue;
				}
				final var outcome = verify(verifier, request, response);
				if (outcome.rejected()) {
					return;
				}
				if (outcome.jwt() != null) {
					verified.add(new Verified(verifier, outcome.jwt()));
				}
			}
		}

		// Only now, when every verifier has passed: a request that is rejected names no one
		exposeJwts(request, verified);
		final var identified = identify(verified);
		try {
			chain.doFilter(request, response);
		} finally {
			if (identified) {
				// dept44's identifier filter clears it too, but only where that filter is registered
				Identifier.remove();
			}
		}
	}

	/**
	 * Hands each verified JWT to the service, as the request attribute {@link #jwtAttribute(String)} names.
	 */
	private static void exposeJwts(final HttpServletRequest request, final List<Verified> verified) {
		verified.forEach(entry -> request.setAttribute(jwtAttribute(entry.verifier().name()), entry.jwt()));
	}

	/**
	 * Sets the caller from the JWT of the verifier that is configured to name it, marked as verified.
	 *
	 * @return whether the request's {@link Identifier} was set here
	 */
	private static boolean identify(final List<Verified> verified) {
		for (final var entry : verified) {
			final var identity = entry.verifier().identity();
			if (identity != null) {
				Identifier.set(Identifier.create()
					.withType(identity.type())
					.withValue(caller(entry.jwt(), identity))
					.withVerified(true));
				return true;
			}
		}
		return false;
	}

	/**
	 * A claim that holds anything but a string is not turned into one: a list would become a name of its own, and show
	 * up in the data rather than on the first request.
	 *
	 * @return the caller the JWT names, or {@code null} if the claim is missing, blank or not a string
	 */
	private static String caller(final Jwt jwt, final Identity identity) {
		return jwt.getClaim(identity.claim()) instanceof final String name && hasText(name) ? name.strip() : null;
	}

	private record Verified(JwtVerifier verifier, Jwt jwt) {
	}

	/**
	 * What a verifier made of a request.
	 *
	 * @param jwt      the JWT it verified, {@code null} if it verified none
	 * @param rejected whether the response is written and the request goes no further
	 */
	private record Outcome(Jwt jwt, boolean rejected) {

		static final Outcome REQUEST_REJECTED = new Outcome(null, true);

		/** The verifier is not required and the request has no header for it. */
		static final Outcome JWT_NOT_SENT = new Outcome(null, false);

		static Outcome verified(final Jwt jwt) {
			return new Outcome(jwt, false);
		}
	}

	@Override
	public void destroy() {
		verifiers.forEach(JwtVerifier::close);
	}

	private boolean isExcluded(final PathContainer path, final HttpServletRequest request) {
		return JwtVerifier.matches(excludedPaths, path) || (JwtVerifier.matches(builtInPaths, path) && builtInEndpoint.test(request));
	}

	/**
	 * @return the verified JWT, {@link Outcome#JWT_NOT_SENT} or {@link Outcome#REQUEST_REJECTED}
	 */
	private Outcome verify(final JwtVerifier verifier, final HttpServletRequest request, final HttpServletResponse response) throws IOException {
		final var headerName = verifier.headerName();
		final var jwt = request.getHeader(headerName);
		if (jwt == null && !verifier.required()) {
			return Outcome.JWT_NOT_SENT;
		}
		if (!hasText(jwt)) {
			// A blank header of a verifier that is not required is rejected too: a caller that sends the header means to be
			// verified, and would otherwise go on as whoever X-Sent-By claims
			reject(verifier, request, response, TITLE_MISSING, DETAIL_MISSING.formatted(headerName));
			return Outcome.REQUEST_REJECTED;
		}

		try {
			// Some issuers encode the signature with standard Base64 instead of base64url; Nimbus decodes both
			final var verified = verifier.jwtDecoder().decode(jwt);
			final var identity = verifier.identity();
			if (identity != null && caller(verified, identity) == null) {
				// Verified, but of no use: the service would go on with whoever X-Sent-By claims
				reject(verifier, request, response, TITLE_INVALID, DETAIL_NAMES_NO_ONE.formatted(headerName, identity.claim()));
				return Outcome.REQUEST_REJECTED;
			}
			return Outcome.verified(verified);
		} catch (final JwtValidationException e) {
			// Expired or not yet valid. Checked before BadJwtException, which it extends
			reject(verifier, request, response, TITLE_INVALID, e.getMessage());
		} catch (final BadJwtException e) {
			// Malformed, wrong signature or a key id the issuer does not publish
			reject(verifier, request, response, TITLE_UNVERIFIED, e.getMessage());
		} catch (final JwtException e) {
			if (e.getCause() instanceof RateLimitReachedException) {
				// The keys were needed again within moments of the last fetches: none could be fetched yet, or the JWT has a
				// key id they don't hold, which a new key published since then may. Either way a retry can pass, so 503. A
				// warning only: an endpoint that is down was logged as an error by the fetch that failed
				LOGGER.warn("JWT verifier '{}' could not verify a {} request: the keys can not be fetched again yet", verifier.name(), request.getMethod());
				writeProblem(response, SERVICE_UNAVAILABLE, TITLE_UNVERIFIED, DETAIL_KEYS_RATE_LIMITED.formatted(headerName));
			} else {
				// The keys could not be fetched; nothing the caller did wrong, so 503 and an error in the log
				LOGGER.error("JWT verifier '{}' could not verify a {} request", verifier.name(), request.getMethod(), e);
				writeProblem(response, SERVICE_UNAVAILABLE, TITLE_UNVERIFIED, DETAIL_KEYS_UNAVAILABLE.formatted(headerName));
			}
		}
		return Outcome.REQUEST_REJECTED;
	}

	/**
	 * The path the container resolved (servlet path + path info), not the raw request URI: "/actuator/../things" is
	 * routed to "/things" and must not count as actuator.
	 */
	private static PathContainer path(final HttpServletRequest request) {
		return PathContainer.parsePath(request.getServletPath() + Objects.toString(request.getPathInfo(), ""), PATH_OPTIONS);
	}

	/**
	 * Logs without the path, which may hold personal data; the request id ties the line to the request log.
	 */
	private void reject(final JwtVerifier verifier, final HttpServletRequest request, final HttpServletResponse response, final String title, final String detail) throws IOException {
		LOGGER.warn("JWT verifier '{}' rejected a {} request: {}: {}", verifier.name(), request.getMethod(), title, detail);
		writeProblem(response, UNAUTHORIZED, title, detail);
	}

	private void writeProblem(final HttpServletResponse response, final HttpStatus status, final String title, final String detail) throws IOException {
		final var problem = Problem.builder()
			.withStatus(status)
			.withTitle(title)
			.withDetail(detail)
			.build();

		response.setStatus(status.value());
		response.setContentType(APPLICATION_PROBLEM_JSON_VALUE);
		response.setCharacterEncoding(UTF_8);
		response.getWriter().write(jsonMapper.writeValueAsString(problem));
	}
}
