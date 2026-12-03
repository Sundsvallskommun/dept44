package se.sundsvall.dept44.rabbitmq.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.amqp.core.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.ConsumeOkEvent;
import org.springframework.amqp.rabbit.listener.ListenerContainerConsumerFailedEvent;
import org.springframework.amqp.rabbit.listener.MissingQueueEvent;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.support.ConsumerCancelledException;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.ContextRefreshedEvent;

import static java.util.Objects.nonNull;

/**
 * Reports DOWN for each listener container that should be running but is not, under {@code stopped} with its queues,
 * and for each one that runs without a consumer on one of its queues, under {@code notConsuming} with those queues. The
 * containers are those in the registry, by listener id, and those the service declares as beans of its own, by bean
 * name, with a {@code bean:} prefix where a listener has the same id. A container bean keeps Spring AMQP's fatal
 * defaults, so it stops for good where a container in the registry keeps trying.
 * <p>
 * A container runs without a consumer while the broker lacks its queue or refuses its login. It keeps trying, and
 * consumes once the queue or the user is back. Spring Boot's rabbit health only checks that a connection opens, and
 * stays UP meanwhile. A queue counts as consumed from once the broker has confirmed a consumer on it, and no longer
 * once the container
 * says the queue is missing or one of its consumers has failed. A cancelled consumer says nothing about the queues: the
 * container has stopped one it no longer needs, while the others go on, or it starts the consumer again, which then
 * says for itself whether its queue is there. A consumer does not say which container it belongs to, so a consumer on
 * a queue counts for every container that listens to it.
 * <p>
 * A container that is not started automatically does not count. Until the context has started the containers, and
 * once it closes, the health is UNKNOWN: the registry's own {@code isRunning()} cannot tell, since it turns false only
 * when the last container stops.
 */
class RabbitListenersHealthIndicator implements HealthIndicator, ApplicationListener<ApplicationEvent> {

	private final ApplicationContext context;
	private final RabbitListenerEndpointRegistry registry;
	/**
	 * The queues each container has a consumer on. The sets are replaced, never changed, so that an update is atomic.
	 */
	private final Map<MessageListenerContainer, Set<String>> consumed = new ConcurrentHashMap<>();
	private volatile boolean started;

	RabbitListenersHealthIndicator(final ApplicationContext context, final RabbitListenerEndpointRegistry registry) {
		this.context = context;
		this.registry = registry;
	}

	@Override
	public Health health() {
		if (!started) {
			return Health.unknown().build();
		}
		final var stopped = new TreeMap<String, List<String>>();
		final var notConsuming = new TreeMap<String, List<String>>();
		final var containers = containers();
		containers.forEach((id, container) -> check(id, container, stopped, notConsuming));
		forgetUnregistered(containers.values());
		if (stopped.isEmpty() && notConsuming.isEmpty()) {
			return Health.up().build();
		}
		final var health = Health.down();
		if (!stopped.isEmpty()) {
			health.withDetail("stopped", stopped);
		}
		if (!notConsuming.isEmpty()) {
			health.withDetail("notConsuming", notConsuming);
		}
		return health.build();
	}

	/**
	 * The context has started the containers just before it says it has refreshed, and says it closes just before it
	 * stops them. The containers' events are recorded either way, since their consumers start before the context has
	 * refreshed.
	 */
	@Override
	public void onApplicationEvent(final ApplicationEvent event) {
		switch (event) {
			case final ContextRefreshedEvent refreshed when refreshed.getApplicationContext() == context -> started = true;
			case final ContextClosedEvent closed when closed.getApplicationContext() == context -> started = false;
			case final ConsumeOkEvent consumeOk -> consumedFrom(consumeOk.getQueue());
			case final MissingQueueEvent missing -> notConsumedFrom(missing.getSource(), missing.getQueue());
			case final ListenerContainerConsumerFailedEvent failed when !(failed.getThrowable() instanceof ConsumerCancelledException) -> consumed.remove(failed.getSource());
			default -> {
				// Nothing about the listener containers
			}
		}
	}

	/**
	 * The event comes from the consumer, which does not say which container it belongs to
	 */
	private void consumedFrom(final String queue) {
		for (final var container : containers().values()) {
			if (queues(container).contains(queue)) {
				consumed.merge(container, Set.of(queue), RabbitListenersHealthIndicator::union);
			}
		}
	}

	/**
	 * Only a container from {@link #containers()} has an entry to change
	 */
	private void notConsumedFrom(final Object container, final String queue) {
		if (container instanceof final MessageListenerContainer listenerContainer) {
			consumed.computeIfPresent(listenerContainer, (_, queues) -> without(queues, queue));
		}
	}

	/**
	 * Puts the container under stopped or under notConsuming, where it is either. A container that is not started
	 * automatically is neither.
	 */
	private void check(final String id, final MessageListenerContainer container, final Map<String, List<String>> stopped, final Map<String, List<String>> notConsuming) {
		if (!container.isAutoStartup()) {
			return;
		}
		if (container.isRunning()) {
			final var withoutConsumer = queuesWithoutConsumer(container);
			if (!withoutConsumer.isEmpty()) {
				notConsuming.put(id, withoutConsumer);
			}
		} else {
			// Forgotten, so that once started again it counts as not consuming until the broker confirms a consumer
			consumed.computeIfPresent(container, RabbitListenersHealthIndicator::keptWhileRunning);
			stopped.put(id, queues(container));
		}
	}

	/**
	 * Decided on the container as it is now: one the service has started since it was found stopped may already have a
	 * consumer. A container is running before it starts its consumers.
	 */
	private static @Nullable Set<String> keptWhileRunning(final MessageListenerContainer container, final Set<String> queues) {
		if (container.isRunning()) {
			return queues;
		}
		return null;
	}

	/**
	 * The containers in the registry, by listener id, and those the service declares as beans of its own, by bean name,
	 * with a {@code bean:} prefix where a listener has the same id. Prototype beans are left out rather than created.
	 */
	private Map<String, MessageListenerContainer> containers() {
		final var containers = new HashMap<String, MessageListenerContainer>();
		for (final var id : registry.getListenerContainerIds()) {
			final var container = registry.getListenerContainer(id);
			if (nonNull(container)) {
				containers.put(id, container);
			}
		}
		final var beans = context.getBeansOfType(MessageListenerContainer.class, false, false);
		for (final var bean : beans.entrySet()) {
			containers.put(uniqueName(bean.getKey(), containers), bean.getValue());
		}
		return containers;
	}

	/**
	 * The bean name, with a {@code bean:} prefix where a listener has the same id. The containers in the registry are not
	 * beans, so a listener id may equal a bean name.
	 */
	private static String uniqueName(final String name, final Map<String, MessageListenerContainer> containers) {
		if (containers.containsKey(name)) {
			return "bean:" + name;
		}
		return name;
	}

	/**
	 * A container the service has unregistered is gone for good. The registry is read as it is now, since a container
	 * registered after the containers were checked may already have a consumer.
	 */
	private void forgetUnregistered(final Collection<MessageListenerContainer> checked) {
		final var registered = registry.getListenerContainers();
		consumed.keySet().removeIf(container -> !checked.contains(container) && !registered.contains(container));
	}

	private List<String> queuesWithoutConsumer(final MessageListenerContainer container) {
		final var consumedFrom = consumed.getOrDefault(container, Set.of());
		final var withoutConsumer = new ArrayList<String>();
		for (final var queue : queues(container)) {
			if (!consumedFrom.contains(queue)) {
				withoutConsumer.add(queue);
			}
		}
		return withoutConsumer;
	}

	private static Set<String> union(final Set<String> queues, final Set<String> more) {
		final var union = new HashSet<>(queues);
		union.addAll(more);
		return Set.copyOf(union);
	}

	private static Set<String> without(final Set<String> queues, final String queue) {
		final var rest = new HashSet<>(queues);
		rest.remove(queue);
		return Set.copyOf(rest);
	}

	static List<String> queues(final MessageListenerContainer container) {
		if (container instanceof final AbstractMessageListenerContainer listenerContainer) {
			return List.of(listenerContainer.getQueueNames());
		}
		return List.of();
	}
}
