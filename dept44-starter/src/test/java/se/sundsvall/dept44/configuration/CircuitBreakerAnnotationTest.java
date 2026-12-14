package se.sundsvall.dept44.configuration;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerAspect;
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that the Resilience4j annotations are applied by services using dept44-starter.
 * <p>
 * Resilience4j only registers its aspects when AspectJ is on the classpath. Without it, {@code @CircuitBreaker} is
 * silently ignored: the circuit breaker is registered and reported healthy, but never records a call.
 */
class CircuitBreakerAnnotationTest {

	private static final String CIRCUIT_BREAKER_NAME = "test";
	private static final int MINIMUM_NUMBER_OF_CALLS = 5;

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, CircuitBreakerAutoConfiguration.class))
		.withUserConfiguration(FailingServiceConfiguration.class)
		.withPropertyValues(
			"resilience4j.circuitbreaker.instances." + CIRCUIT_BREAKER_NAME + ".minimumNumberOfCalls=" + MINIMUM_NUMBER_OF_CALLS,
			"resilience4j.circuitbreaker.instances." + CIRCUIT_BREAKER_NAME + ".slidingWindowSize=10",
			"resilience4j.circuitbreaker.instances." + CIRCUIT_BREAKER_NAME + ".failureRateThreshold=50");

	@Test
	void circuitBreakerAspectIsRegistered() {
		contextRunner.run(context -> assertThat(context).hasSingleBean(CircuitBreakerAspect.class));
	}

	@Test
	void circuitBreakerAnnotationOpensCircuit() {
		contextRunner.run(context -> {
			final var service = context.getBean(FailingService.class);
			final var circuitBreaker = context.getBean(CircuitBreakerRegistry.class).circuitBreaker(CIRCUIT_BREAKER_NAME);

			for (var i = 0; i < MINIMUM_NUMBER_OF_CALLS; i++) {
				assertThatThrownBy(service::call).isInstanceOf(IllegalStateException.class);
			}

			assertThat(circuitBreaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(MINIMUM_NUMBER_OF_CALLS);
			assertThat(circuitBreaker.getState()).isEqualTo(OPEN);
			assertThatThrownBy(service::call).isInstanceOf(CallNotPermittedException.class);
		});
	}

	@Configuration(proxyBeanMethods = false)
	static class FailingServiceConfiguration {

		@Bean
		FailingService failingService() {
			return new FailingService();
		}
	}

	static class FailingService {

		@CircuitBreaker(name = CIRCUIT_BREAKER_NAME)
		public String call() {
			throw new IllegalStateException("Integration failed");
		}
	}
}
