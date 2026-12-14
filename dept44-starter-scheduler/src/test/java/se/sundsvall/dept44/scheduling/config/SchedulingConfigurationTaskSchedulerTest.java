package se.sundsvall.dept44.scheduling.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A service that relies on the starter, without its own {@code @EnableScheduling}, must get Spring Boot's
 * {@code taskScheduler} and its {@code spring.task.scheduling.*} settings.
 */
class SchedulingConfigurationTaskSchedulerTest {

	private static final String TEST_CLASSES = SchedulingConfigurationTaskSchedulerTest.class.getProtectionDomain().getCodeSource().getLocation().toString();

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner(SchedulingConfigurationTaskSchedulerTest::contextWithoutTestClasses)
		.withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class, SchedulingConfiguration.class))
		.withBean(DataSource.class, () -> mock(DataSource.class));

	@Test
	void taskSchedulerUsesTheConfiguredPoolSize() {
		contextRunner.withPropertyValues("spring.task.scheduling.pool.size=3").run(context -> {
			final var taskScheduler = context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
			final var corePoolSize = taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize();

			assertThat(corePoolSize).isEqualTo(3);
		});
	}

	@Test
	void scheduledMethodsRunOnTheTaskScheduler() {
		contextRunner
			.withPropertyValues("spring.task.scheduling.thread-name-prefix=dept44-test-")
			.withBean(ThreadRecordingJob.class)
			.run(context -> {
				final var job = context.getBean(ThreadRecordingJob.class);
				final var threadName = job.threadName.get(5, TimeUnit.SECONDS);

				assertThat(threadName).startsWith("dept44-test-");
			});
	}

	/**
	 * The starter scans se.sundsvall.dept44.scheduling. In a service that package holds only the starter's own classes,
	 * but in this module it also holds the configurations of the other tests, which must stay out of this context.
	 */
	private static ConfigurableApplicationContext contextWithoutTestClasses() {
		final var context = new AnnotationConfigApplicationContext();
		context.setResourceLoader(new PathMatchingResourcePatternResolver() {

			@Override
			public Resource[] getResources(final String locationPattern) throws IOException {
				final var resources = new ArrayList<Resource>();
				for (final var resource : super.getResources(locationPattern)) {
					if (!resource.getURL().toString().startsWith(TEST_CLASSES)) {
						resources.add(resource);
					}
				}
				return resources.toArray(Resource[]::new);
			}
		});
		return context;
	}

	static class ThreadRecordingJob {

		private final CompletableFuture<String> threadName = new CompletableFuture<>();

		@Scheduled(fixedDelay = 60_000)
		void run() {
			threadName.complete(Thread.currentThread().getName());
		}
	}
}
