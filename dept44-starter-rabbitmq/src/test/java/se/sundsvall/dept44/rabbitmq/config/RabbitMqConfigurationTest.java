package se.sundsvall.dept44.rabbitmq.config;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;
import org.jspecify.annotations.NullUnmarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.listener.ListenerExecutionFailedException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.config.DirectRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.config.StatelessRetryOperationsInterceptor;
import org.springframework.amqp.rabbit.connection.AbstractConnectionFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.ThreadChannelConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.ListenerContainerConsumerFailedEvent;
import org.springframework.amqp.rabbit.listener.QueuesNotAvailableException;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.adapter.AbstractAdaptableMessageListener;
import org.springframework.amqp.rabbit.listener.adapter.BatchMessagingMessageListenerAdapter;
import org.springframework.amqp.rabbit.listener.api.RabbitListenerErrorHandler;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.rabbitmq.autoconfigure.RabbitListenerRetrySettingsCustomizer;
import org.springframework.boot.rabbitmq.autoconfigure.RabbitTemplateConfigurer;
import org.springframework.boot.rabbitmq.autoconfigure.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.rabbitmq.autoconfigure.health.RabbitHealthContributorAutoConfiguration;
import org.springframework.boot.rabbitmq.health.RabbitHealthIndicator;
import org.springframework.boot.retry.RetryPolicySettings;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ErrorHandler;
import se.sundsvall.dept44.rabbitmq.Dept44RabbitPublisher;
import se.sundsvall.dept44.rabbitmq.TransientFailures;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;

@ExtendWith(OutputCaptureExtension.class)
@NullUnmarked
class RabbitMqConfigurationTest {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withInitializer(context -> new RabbitMqDefaultPropertiesEnvironmentPostProcessor().postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
		.withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, RabbitAutoConfiguration.class, RabbitMqConfiguration.class));

	@Test
	void templateAndListenersUseTheJsonConverter() {
		contextRunner.run(context -> {
			assertThat(context).hasSingleBean(Dept44RabbitPublisher.class).hasSingleBean(MessageConverter.class);
			final var converter = context.getBean(MessageConverter.class);
			assertThat(context.getBean(RabbitTemplate.class).getMessageConverter()).isSameAs(converter);
			// The container factory has no getter for its converter
			assertThat(context.getBean(SimpleRabbitListenerContainerFactory.class)).hasFieldOrPropertyWithValue("messageConverter", converter);
		});
	}

	@Test
	void requestIdAndLogAdviceComeFirstInTheListenerAdviceChain() {
		contextRunner.run(context -> {
			final var adviceChain = context.getBean(SimpleRabbitListenerContainerFactory.class).getAdviceChain();

			assertThat(adviceChain).hasSize(3);
			assertThat(adviceChain[0]).isInstanceOf(RequestIdListenerAdvice.class);
			assertThat(adviceChain[1]).isInstanceOf(ListenerLogAdvice.class);
			assertThat(adviceChain[2]).isInstanceOf(StatelessRetryOperationsInterceptor.class);
		});
		contextRunner.withPropertyValues("spring.rabbitmq.listener.simple.retry.enabled=false")
			.run(context -> assertThat(context.getBean(SimpleRabbitListenerContainerFactory.class).getAdviceChain())
				.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, ListenerLogAdvice.class));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"spring.rabbitmq.listener.simple.acknowledge-mode=manual",
		"spring.rabbitmq.listener.simple.acknowledge-mode=none"
	})
	void noLineForEachMessageWhenTheContainerDoesNotSettleEachOneAsTheListenerEnds(final String property) {
		contextRunner.withPropertyValues(property)
			.run(context -> assertThat(context.getBean(SimpleRabbitListenerContainerFactory.class).getAdviceChain())
				.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, StatelessRetryOperationsInterceptor.class));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"spring.rabbitmq.listener.direct.acknowledge-mode=manual",
		"spring.rabbitmq.listener.direct.acknowledge-mode=none"
	})
	void noLineForEachMessageWhenADirectContainerDoesNotSettleEachOneAsTheListenerEnds(final String property) {
		contextRunner.withPropertyValues("spring.rabbitmq.listener.type=direct", property)
			.run(context -> assertThat(context.getBean(DirectRabbitListenerContainerFactory.class).getAdviceChain())
				.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, StatelessRetryOperationsInterceptor.class));
	}

	@Test
	void aBatchSizeAboveOneWithoutABatchListenerFailsTheStartup() {
		// The container would put back the messages handled before a failed one, with a basic.nack the delivery limit does
		// not count
		contextRunner.withPropertyValues("spring.rabbitmq.listener.simple.batch-size=2").run(context -> assertThat(context).hasFailed()
			.getFailure()
			.rootCause()
			.isInstanceOf(IllegalStateException.class)
			.hasMessageStartingWith("spring.rabbitmq.listener.simple.batch-size above 1 requires spring.rabbitmq.listener.simple.consumer-batch-enabled=true"));
	}

	@Test
	void aBatchSizeOnTheListenerWithoutABatchListenerFailsTheStartup() {
		// @RabbitListener(batchSize) overrides the factory's batch size, and leaves consumerBatchEnabled off
		contextRunner.withUserConfiguration(BatchSizeListener.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageStartingWith("Listener dept44.batch-size on queues [dept44.batch-size] has a batch size of 10, which requires consumerBatchEnabled on its container factory"));
	}

	@Test
	void aBatchSizeOnAFactorySetUpInCodeWithoutABatchListenerFailsTheStartup() {
		contextRunner.withUserConfiguration(BatchSizeFactory.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageStartingWith("Listener dept44.factory-batch-size on queues [dept44.factory-batch-size] has a batch size of 2, which requires consumerBatchEnabled"));
	}

	@Test
	void aBatchSizeOnABatchListenerStarts() {
		contextRunner.withUserConfiguration(BatchSizeBatchListener.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false", "spring.rabbitmq.listener.simple.consumer-batch-enabled=true")
			.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void aBatchSizeForTheSimpleContainerDoesNotMatterWithTheDirectOne() {
		contextRunner.withPropertyValues("spring.rabbitmq.listener.type=direct", "spring.rabbitmq.listener.simple.batch-size=2")
			.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void aLineForEachMessageWhenSeveralAreSettledTogetherAsTheListenerEnds() {
		// A batch listener's batch is settled as one
		contextRunner.withPropertyValues("spring.rabbitmq.listener.simple.consumer-batch-enabled=true", "spring.rabbitmq.listener.simple.batch-size=2")
			.run(context -> assertThat(context.getBean(SimpleRabbitListenerContainerFactory.class).getAdviceChain())
				.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, ListenerLogAdvice.class, StatelessRetryOperationsInterceptor.class));
		// A direct container acknowledges those already handled before it rejects one
		contextRunner.withPropertyValues("spring.rabbitmq.listener.type=direct", "spring.rabbitmq.listener.direct.messages-per-ack=2")
			.run(context -> assertThat(context.getBean(DirectRabbitListenerContainerFactory.class).getAdviceChain())
				.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, ListenerLogAdvice.class, StatelessRetryOperationsInterceptor.class));
	}

	@Test
	void listenersPrefetchOneMessage() {
		contextRunner.run(context -> assertThat(context.getBean(SimpleRabbitListenerContainerFactory.class))
			.extracting("prefetchCount")
			.isEqualTo(1));
	}

	@Test
	void errorHandlersAndRepliesCarryTheRequestIdBeforeTheContainersStart() {
		RecordingContainers.ERROR_HANDLERS_AT_START.clear();
		RecordingContainers.REPLY_POST_PROCESSORS_AT_START.clear();

		contextRunner.withUserConfiguration(RecordingContainers.class).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(RecordingContainers.ERROR_HANDLERS_AT_START).singleElement().isInstanceOf(RequestIdErrorHandler.class);
			assertThat(RecordingContainers.REPLY_POST_PROCESSORS_AT_START).singleElement()
				.satisfies(postProcessors -> assertThat(postProcessors).singleElement().isInstanceOf(RequestIdHeaders.class));
		});
	}

	@Test
	void transientFailuresAreRetriedAndRecovered() {
		contextRunner.run(context -> {
			assertThat(context).hasSingleBean(TransientFailures.class);
			assertThat(context).getBean(MessageRecoverer.class).isInstanceOf(TransientFailureRecoverer.class);
			assertThat(context).getBean(RabbitListenerRetrySettingsCustomizer.class).isNotNull();
		});
	}

	@Test
	void aServicesOwnTransientFailuresDecideBothTheRetryAndWhatBecomesOfTheMessage() {
		final var transientFailures = TransientFailures.defaults().withOutage(ProtocolException.class::isInstance);
		final var message = new Message(new byte[0]);
		final var failure = new ListenerExecutionFailedException("Listener method failed", new UncheckedIOException(new ProtocolException("unexpected end of stream")), message);

		contextRunner.withBean(TransientFailures.class, () -> transientFailures).run(context -> {
			final var settings = new RetryPolicySettings();
			context.getBean(RabbitListenerRetrySettingsCustomizer.class).customize(settings);

			assertThat(settings.getExceptionPredicate()).accepts(failure);
			assertThatExceptionOfType(ListenerExecutionFailedException.class)
				.isThrownBy(() -> context.getBean(MessageRecoverer.class).recover(message, failure))
				.withCauseInstanceOf(ImmediateRequeueAmqpException.class);
		});
	}

	@Test
	void aListenerRetriesForFifteenMinutesAtMost() {
		contextRunner.run(context -> {
			final var settings = new RetryPolicySettings();

			context.getBean(RabbitListenerRetrySettingsCustomizer.class).customize(settings);

			// The broker's consumer_timeout of 30 minutes leaves the last attempt as long again
			assertThat(settings.createRetryPolicy().getTimeout()).isEqualTo(Duration.ofMinutes(15));
		});
	}

	@Test
	void aRetryCustomizerOfTheServicesOwnRunsAfterTheStarters() {
		final var seenByTheService = new CopyOnWriteArrayList<Predicate<Throwable>>();
		final var message = new Message(new byte[0]);
		final var outage = new ListenerExecutionFailedException("Listener method failed", new ConnectException("Connection refused"), message);
		final var bug = new ListenerExecutionFailedException("Listener method failed", new IllegalStateException("a bug"), message);

		// Spring Boot calls the customizers as it sets up the retry of its listener container factory
		contextRunner.withBean("serviceRetryCustomizer", RabbitListenerRetrySettingsCustomizer.class, () -> settings -> seenByTheService.add(settings.getExceptionPredicate()))
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(seenByTheService).singleElement().satisfies(predicate -> assertThat(predicate).accepts(outage).rejects(bug));
			});
	}

	@Test
	void listenersReportTheirHealthAsRabbitListeners() {
		contextRunner.run(context -> assertThat(context).hasBean("rabbitListenersHealthIndicator")
			.hasSingleBean(RabbitListenersHealthIndicator.class));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"management.health.rabbit-listeners.enabled=false", "management.health.defaults.enabled=false"
	})
	void theListenersHealthCanBeTurnedOff(final String property) {
		contextRunner.withPropertyValues(property).run(context -> assertThat(context)
			.doesNotHaveBean(RabbitListenersHealthIndicator.class));
	}

	/**
	 * As for a service that sets missing-queues-fatal back to true, and whose queue is then removed. Restarting the pod
	 * would not help: it would fail its startup, and answer no REST calls, until the queue is back. A container in the
	 * registry shows as stopped in rabbitListeners instead.
	 */
	@Test
	void aListenerContainerStoppedForGoodLeavesTheApplicationLive() {
		contextRunner.withConfiguration(AutoConfigurations.of(ApplicationAvailabilityAutoConfiguration.class)).run(context -> {
			assertThat(context).hasNotFailed();
			// As SpringApplication sets it once the application has started, which the context runner does not
			AvailabilityChangeEvent.publish(context, LivenessState.CORRECT);
			final var stopped = new SimpleMessageListenerContainer();

			context.publishEvent(new ListenerContainerConsumerFailedEvent(stopped, "Consumer queue(s) not available",
				new QueuesNotAvailableException("Cannot prepare queue for listener", new IOException("NOT_FOUND")), true));

			assertThat(context.getBean(ApplicationAvailability.class).getLivenessState()).isEqualTo(LivenessState.CORRECT);
		});
	}

	@Test
	void theRabbitHealthCheckRunsOnTheListenersConnection() {
		contextRunner.withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
			.run(context -> assertThat(context).getBean("rabbitHealthContributor")
				.isInstanceOfSatisfying(RabbitHealthIndicator.class, indicator -> assertOnTheListenersConnection(indicator, context.getBean(RabbitTemplate.class))));
	}

	@Test
	void eachTemplateGetsARabbitHealthCheckOnTheListenersConnection() {
		contextRunner.withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
			.withUserConfiguration(TwoTemplates.class)
			.run(context -> {
				final var contributor = context.getBean("rabbitHealthContributor", CompositeHealthContributor.class);
				assertThat(contributor.getContributor("fooTemplate"))
					.isInstanceOfSatisfying(RabbitHealthIndicator.class, indicator -> assertOnTheListenersConnection(indicator, context.getBean("fooTemplate", RabbitTemplate.class)));
				assertThat(contributor.getContributor("barTemplate"))
					.isInstanceOfSatisfying(RabbitHealthIndicator.class, indicator -> assertOnTheListenersConnection(indicator, context.getBean("barTemplate", RabbitTemplate.class)));
			});
	}

	@Test
	void theRabbitHealthCheckRunsOnTheListenersConnectionAlsoWhereTheFactoryWouldPublishOnItsOwn() {
		// A ThreadChannelConnectionFactory sets every template to publish on a connection of its own. It has no correlated
		// confirms, so the service would declare its own publisher
		contextRunner.withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
			.withBean(ThreadChannelConnectionFactory.class, () -> new ThreadChannelConnectionFactory(new com.rabbitmq.client.ConnectionFactory()))
			.withBean(Dept44RabbitPublisher.class, () -> mock(Dept44RabbitPublisher.class))
			.run(context -> assertThat(context).getBean("rabbitHealthContributor")
				.isInstanceOfSatisfying(RabbitHealthIndicator.class, indicator -> assertOnTheListenersConnection(indicator, context.getBean(RabbitTemplate.class))));
	}

	@Test
	void theRabbitHealthCheckIsTurnedOffAsSpringBoots() {
		contextRunner.withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
			.withPropertyValues("management.health.rabbit.enabled=false")
			.run(context -> assertThat(context).doesNotHaveBean("rabbitHealthContributor"));
	}

	@Test
	void aServicesOwnRabbitHealthIndicatorWins() {
		final var indicator = mock(HealthIndicator.class);

		contextRunner.withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
			.withBean("rabbitHealthIndicator", HealthIndicator.class, () -> indicator)
			.run(context -> assertThat(context).doesNotHaveBean("rabbitHealthContributor").getBean("rabbitHealthIndicator").isSameAs(indicator));
	}

	private static void assertOnTheListenersConnection(final RabbitHealthIndicator indicator, final RabbitTemplate templateBean) {
		assertThat(indicator).extracting("rabbitTemplate").isInstanceOfSatisfying(RabbitTemplate.class, template -> {
			assertThat(template).isNotSameAs(templateBean);
			assertThat(template.getConnectionFactory()).isSameAs(templateBean.getConnectionFactory());
			assertThat(template.isUsePublisherConnection()).isFalse();
		});
	}

	@Test
	void everyConnectionFactoryRunsTheDeliveriesOnVirtualThreadsNamedAfterIt() {
		contextRunner.withUserConfiguration(OwnConnectionFactory.class).run(context -> {
			final var connectionFactory = context.getBean(CachingConnectionFactory.class);

			assertRunsOnVirtualThreadsNamed(connectionFactory, "ownConnectionFactory-");
			assertRunsOnVirtualThreadsNamed((AbstractConnectionFactory) connectionFactory.getPublisherConnectionFactory(), "ownConnectionFactory-");
		});
	}

	private static void assertRunsOnVirtualThreadsNamed(final AbstractConnectionFactory connectionFactory, final String prefix) throws Exception {
		final Callable<Thread> currentThread = Thread::currentThread;
		final var thread = ((ExecutorService) ReflectionTestUtils.getField(connectionFactory, "executorService")).submit(currentThread).get();

		assertThat(thread.isVirtual()).isTrue();
		assertThat(thread.getName()).startsWith(prefix);
	}

	@Test
	void aServicesOwnRecovererWins() {
		final var recoverer = mock(MessageRecoverer.class);

		contextRunner.withBean(MessageRecoverer.class, () -> recoverer)
			.run(context -> assertThat(context).getBean(MessageRecoverer.class).isSameAs(recoverer));
	}

	@Test
	void publishesOnAConnectionOfItsOwnWithTheRequestId() {
		contextRunner.run(context -> assertPublisherConnectionAndRequestId(context.getBean(RabbitTemplate.class)));
	}

	@Test
	void aServicesOwnTemplatePublishesOnAConnectionOfItsOwnWithTheRequestId() {
		contextRunner.withUserConfiguration(OwnTemplate.class).run(context -> {
			assertThat(context).hasSingleBean(RabbitTemplate.class);
			assertPublisherConnectionAndRequestId(context.getBean(RabbitTemplate.class));
		});
	}

	@Test
	void aTransactedTemplateWithoutPublisherConfirmsPublishesOnTheListenersChannelWithTheRequestId() {
		// The starter's publisher fails without the confirms, so only a service without it gets here, such as one with two
		// templates and neither of them primary
		contextRunner.withUserConfiguration(TransactedTemplate.class)
			.withPropertyValues("spring.rabbitmq.publisher-confirm-type=none")
			.withBean(Dept44RabbitPublisher.class, () -> mock(Dept44RabbitPublisher.class))
			.run(context -> {
				final var rabbitTemplate = context.getBean(RabbitTemplate.class);
				assertThat(rabbitTemplate.isUsePublisherConnection()).isFalse();
				assertThat(rabbitTemplate.getBeforePublishPostProcessors()).singleElement().isInstanceOf(RequestIdHeaders.class);
			});
	}

	/**
	 * RabbitMQ closes a channel that is asked for both a transaction and publisher confirms, so every publish would fail
	 * as if the broker could not be reached
	 */
	@ParameterizedTest
	@ValueSource(strings = {
		"correlated", "simple"
	})
	void aTransactedTemplateFailsTheStartupWhileThePublisherConfirms(final String confirmType) {
		contextRunner.withUserConfiguration(TransactedTemplate.class)
			.withPropertyValues("spring.rabbitmq.publisher-confirm-type=" + confirmType)
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("RabbitTemplate 'rabbitTemplate' is channel-transacted, which RabbitMQ does not allow on a connection with publisher confirms. "
					+ "Leave out the transaction, since Dept44RabbitPublisher depends on the confirms"));
	}

	@Test
	void aTransactedListenerContainerFailsTheStartupWhileThePublisherConfirms() {
		contextRunner.withUserConfiguration(TransactedListener.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageStartingWith("Listener dept44.transacted on queues [dept44.transacted] is channel-transacted, which RabbitMQ does not allow on a connection with publisher confirms"));
	}

	@Test
	void aFactoryGivenAnotherFactorysAdviceChainGetsTheAdviceOnce() {
		contextRunner.withUserConfiguration(CopiedAdviceChain.class).run(context -> assertThat(context.getBean("copiedFactory", SimpleRabbitListenerContainerFactory.class).getAdviceChain())
			.hasExactlyElementsOfTypes(RequestIdListenerAdvice.class, ListenerLogAdvice.class, StatelessRetryOperationsInterceptor.class));
	}

	private static void assertPublisherConnectionAndRequestId(final RabbitTemplate rabbitTemplate) {
		assertThat(rabbitTemplate.isUsePublisherConnection()).isTrue();
		assertThat(rabbitTemplate.getBeforePublishPostProcessors()).singleElement().isInstanceOf(RequestIdHeaders.class);
	}

	@Test
	void jsonIsWrittenWithTheServicesMapperAndWithoutTypeHeaders() {
		contextRunner.withPropertyValues("spring.jackson.property-naming-strategy=SNAKE_CASE").run(context -> {
			final var converter = context.getBean(MessageConverter.class);

			final var message = converter.toMessage(new Payload("value", LocalDate.of(2026, 10, 19)), new MessageProperties());

			assertThatJson(new String(message.getBody(), UTF_8)).isEqualTo("{\"some_value\":\"value\",\"some_date\":\"2026-10-19\"}");
			assertThat(message.getMessageProperties().getContentType()).isEqualTo(MessageProperties.CONTENT_TYPE_JSON);
			assertThat(message.getMessageProperties().getHeaders()).isEmpty();
		});
	}

	@Test
	void jsonIsWrittenWithoutTheIndentationOfTheServicesRestApi() {
		// As dept44-starter sets it for the REST API
		contextRunner.withPropertyValues("spring.jackson.serialization.indent-output=true").run(context -> {
			final var payload = new Payload("value", LocalDate.of(2026, 10, 19));

			final var message = context.getBean(MessageConverter.class).toMessage(payload, new MessageProperties());

			assertThat(new String(message.getBody(), UTF_8)).isEqualTo("{\"someValue\":\"value\",\"someDate\":\"2026-10-19\"}");
			// The service's own mapper still indents
			assertThat(context.getBean(JsonMapper.class).writeValueAsString(payload)).contains("\n");
		});
	}

	@Test
	void jsonIsReadAsTheListenersParameterType() {
		contextRunner.run(context -> {
			final var converter = context.getBean(MessageConverter.class);
			final var message = converter.toMessage(new Payload("value", LocalDate.of(2026, 10, 19)), new MessageProperties());
			message.getMessageProperties().setInferredArgumentType(Payload.class);

			assertThat(converter.fromMessage(message)).isEqualTo(new Payload("value", LocalDate.of(2026, 10, 19)));
		});
	}

	@Test
	void aServicesOwnConverterWins() {
		contextRunner.withBean(MessageConverter.class, SimpleMessageConverter::new).run(context -> {
			assertThat(context).hasSingleBean(MessageConverter.class).getBean(MessageConverter.class).isInstanceOf(SimpleMessageConverter.class);
			assertThat(context.getBean(RabbitTemplate.class).getMessageConverter()).isInstanceOf(SimpleMessageConverter.class);
		});
	}

	@Test
	void aServicesOwnPublisherWins() {
		final var publisher = mock(Dept44RabbitPublisher.class);

		contextRunner.withBean(Dept44RabbitPublisher.class, () -> publisher)
			.run(context -> assertThat(context).getBean(Dept44RabbitPublisher.class).isSameAs(publisher));
	}

	@Test
	void noRabbitAdminDeclaresAnything() {
		contextRunner.run(context -> assertThat(context).doesNotHaveBean(AmqpAdmin.class));
	}

	@Test
	void publishConfirmTimeout() {
		contextRunner.run(context -> assertThat(context.getBean(RabbitMqProperties.class).publishConfirmTimeout()).isEqualTo(Duration.ofSeconds(5)));
		contextRunner.withPropertyValues("dept44.rabbitmq.publish-confirm-timeout=750ms")
			.run(context -> assertThat(context.getBean(RabbitMqProperties.class).publishConfirmTimeout()).isEqualTo(Duration.ofMillis(750)));
	}

	@Test
	void publishConfirmTimeoutThatIsNotPositiveFailsTheStartup() {
		contextRunner.withPropertyValues("dept44.rabbitmq.publish-confirm-timeout=0").run(context -> assertThat(context).hasFailed()
			.getFailure()
			.rootCause()
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("The confirm timeout must be positive, was PT0S"));
	}

	@Test
	void overridingPublisherConfirmsFailsTheStartup() {
		contextRunner.withPropertyValues("spring.rabbitmq.publisher-confirm-type=simple").run(context -> assertThat(context).hasFailed()
			.getFailure()
			.rootCause()
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("Dept44RabbitPublisher requires spring.rabbitmq.publisher-confirm-type=correlated"));
	}

	@Test
	void overridingPublisherReturnsFailsTheStartup() {
		contextRunner.withPropertyValues("spring.rabbitmq.publisher-returns=false").run(context -> assertThat(context).hasFailed()
			.getFailure()
			.rootCause()
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("Dept44RabbitPublisher requires spring.rabbitmq.publisher-returns=true"));
	}

	@Test
	void overridingMandatoryFailsTheStartup() {
		contextRunner.withPropertyValues("spring.rabbitmq.template.mandatory=false").run(context -> assertThat(context).hasFailed()
			.getFailure()
			.rootCause()
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("Dept44RabbitPublisher requires spring.rabbitmq.template.mandatory=true"));
	}

	@Test
	void twoTemplatesWithoutAPrimaryOneLeaveOutThePublisher() {
		contextRunner.withUserConfiguration(TwoTemplates.class).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(Dept44RabbitPublisher.class);
		});
	}

	@Test
	void twoTemplatesWithAPrimaryOneGiveThePublisherThePrimaryOne() {
		contextRunner.withUserConfiguration(TwoTemplates.class, PrimaryTemplate.class).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBean(Dept44RabbitPublisher.class)).hasFieldOrPropertyWithValue("rabbitTemplate", context.getBean("primaryTemplate"));
		});
	}

	@Test
	void warnsAboutAListenerWhoseMessagesSpringAmqpPutsBackUncounted(final CapturedOutput output) {
		contextRunner.withUserConfiguration(SettlingListeners.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(output.getOut())
					.contains("on queues [dept44.channel] may settle a message itself")
					.contains("on queues [dept44.error-handler] may settle a message itself")
					// Spring AMQP rejects an async listener's failed message, one at a time
					.doesNotContain("[dept44.async] may settle")
					.doesNotContain("[dept44.plain] may settle");
			});
	}

	@Test
	void doesNotWarnAboutABatchListenerWhoseBatchIsDeadLetteredInstead(final CapturedOutput output) {
		contextRunner.withUserConfiguration(BatchListener.class)
			.withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false", "spring.rabbitmq.listener.simple.consumer-batch-enabled=true",
				"spring.rabbitmq.listener.simple.batch-size=2")
			.run(context -> {
				assertThat(context).hasNotFailed();
				// A batch listener may settle a message itself, as far as Spring AMQP knows
				assertThat(context.getBean(RabbitListenerEndpointRegistry.class).getListenerContainers()).singleElement()
					.satisfies(container -> assertThat(((AbstractMessageListenerContainer) container).getMessageListener())
						.isInstanceOfSatisfying(BatchMessagingMessageListenerAdapter.class, listener -> assertThat(listener.maySettleDelivery()).isTrue()));
				assertThat(output.getOut()).doesNotContain("[dept44.batch] may settle");
			});
	}

	record Payload(String someValue, LocalDate someDate) {
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnTemplate {

		@Bean
		RabbitTemplate rabbitTemplate(final RabbitTemplateConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var rabbitTemplate = new RabbitTemplate();
			configurer.configure(rabbitTemplate, connectionFactory);
			return rabbitTemplate;
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnConnectionFactory {

		@Bean
		CachingConnectionFactory ownConnectionFactory() {
			final var connectionFactory = new CachingConnectionFactory("localhost");
			connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
			connectionFactory.setPublisherReturns(true);
			// Replaced by the starter's
			connectionFactory.setExecutor(mock(ExecutorService.class));
			return connectionFactory;
		}
	}

	/**
	 * As a service with a template for each of two vhosts, neither named rabbitTemplate
	 */
	@Configuration(proxyBeanMethods = false)
	static class TwoTemplates {

		@Bean
		RabbitTemplate fooTemplate(final RabbitTemplateConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var rabbitTemplate = new RabbitTemplate();
			configurer.configure(rabbitTemplate, connectionFactory);
			return rabbitTemplate;
		}

		@Bean
		RabbitTemplate barTemplate(final RabbitTemplateConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var rabbitTemplate = new RabbitTemplate();
			configurer.configure(rabbitTemplate, connectionFactory);
			return rabbitTemplate;
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class PrimaryTemplate {

		@Bean
		@Primary
		RabbitTemplate primaryTemplate(final RabbitTemplateConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var rabbitTemplate = new RabbitTemplate();
			configurer.configure(rabbitTemplate, connectionFactory);
			return rabbitTemplate;
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class TransactedTemplate {

		@Bean
		RabbitTemplate rabbitTemplate(final RabbitTemplateConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var rabbitTemplate = new RabbitTemplate();
			configurer.configure(rabbitTemplate, connectionFactory);
			rabbitTemplate.setChannelTransacted(true);
			return rabbitTemplate;
		}
	}

	/**
	 * Never started
	 */
	@Configuration(proxyBeanMethods = false)
	static class TransactedListener {

		@Bean
		SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(final SimpleRabbitListenerContainerFactoryConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var factory = new SimpleRabbitListenerContainerFactory();
			configurer.configure(factory, connectionFactory);
			factory.setChannelTransacted(true);
			return factory;
		}

		@RabbitListener(id = "dept44.transacted", queues = "dept44.transacted")
		void listen(final String payload) {
			// Never started
		}
	}

	/**
	 * A second factory set up from Spring Boot's, which the advisor has already been through
	 */
	@Configuration(proxyBeanMethods = false)
	static class CopiedAdviceChain {

		@Bean
		SimpleRabbitListenerContainerFactory copiedFactory(final SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory) {
			final var factory = new SimpleRabbitListenerContainerFactory();
			factory.setAdviceChain(rabbitListenerContainerFactory.getAdviceChain());
			return factory;
		}
	}

	/**
	 * Containers that record the error handler and the reply post-processors they start with, instead of connecting to a
	 * broker.
	 */
	@Configuration(proxyBeanMethods = false)
	static class RecordingContainers {

		static final List<ErrorHandler> ERROR_HANDLERS_AT_START = new CopyOnWriteArrayList<>();
		static final List<MessagePostProcessor[]> REPLY_POST_PROCESSORS_AT_START = new CopyOnWriteArrayList<>();

		@Bean
		SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(final SimpleRabbitListenerContainerFactoryConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var factory = new SimpleRabbitListenerContainerFactory() {
				@Override
				protected SimpleMessageListenerContainer createContainerInstance() {
					return new SimpleMessageListenerContainer() {
						@Override
						protected void doStart() {
							ERROR_HANDLERS_AT_START.add(getErrorHandler());
							REPLY_POST_PROCESSORS_AT_START.add(((AbstractAdaptableMessageListener) getMessageListener()).getBeforeSendReplyPostProcessors());
						}
					};
				}
			};
			configurer.configure(factory, connectionFactory);
			return factory;
		}

		@RabbitListener(queues = "dept44.recorded")
		void listen(final String payload) {
			// Never started
		}
	}

	/**
	 * Never started
	 */
	static class SettlingListeners {

		@RabbitListener(queues = "dept44.channel")
		void channel(final String payload, final Channel channel) {
			// Never started
		}

		@RabbitListener(queues = "dept44.error-handler", errorHandler = "rethrow")
		void errorHandler(final String payload) {
			// Never started
		}

		@RabbitListener(queues = "dept44.async")
		CompletableFuture<Void> async(final String payload) {
			return CompletableFuture.completedFuture(null);
		}

		@RabbitListener(queues = "dept44.plain")
		void plain(final String payload) {
			// Never started
		}

		@Bean
		static RabbitListenerErrorHandler rethrow() {
			return (amqpMessage, channel, message, exception) -> {
				throw exception;
			};
		}
	}

	static class BatchListener {

		@RabbitListener(queues = "dept44.batch")
		void batch(final List<Message> messages) {
			// Never started
		}
	}

	static class BatchSizeListener {

		@RabbitListener(id = "dept44.batch-size", queues = "dept44.batch-size", batchSize = "10")
		void listen(final String payload) {
			// Never started
		}
	}

	static class BatchSizeBatchListener {

		@RabbitListener(id = "dept44.batch-size", queues = "dept44.batch-size", batchSize = "10")
		void listen(final List<Message> messages) {
			// Never started
		}
	}

	static class BatchSizeFactory {

		@Bean
		SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(final SimpleRabbitListenerContainerFactoryConfigurer configurer, final ConnectionFactory connectionFactory) {
			final var factory = new SimpleRabbitListenerContainerFactory();
			configurer.configure(factory, connectionFactory);
			factory.setBatchSize(2);
			return factory;
		}

		@RabbitListener(id = "dept44.factory-batch-size", queues = "dept44.factory-batch-size")
		void listen(final String payload) {
			// Never started
		}
	}
}
