package se.sundsvall.dept44.scheduling.config;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.ExtendedLockConfigurationExtractor;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Configuration for scheduling and locking tasks.
 * <p>
 * Uses {@link JdbcTemplateLockProvider} for locking tasks.
 * <p>
 * Locks tasks for at most 2 minutes.
 * <p>
 * Uses {@link EnableSchedulerLock} for locking tasks.
 *
 * @see JdbcTemplateLockProvider
 * @see EnableSchedulerLock
 */
// Before Spring Boot's TaskSchedulingAutoConfiguration: it only creates the taskScheduler bean if scheduling is already
// enabled. Sorted by name, this class would come after it, and scheduled tasks would run on Spring's single-thread
// fallback executor with every spring.task.scheduling.* property ignored.
@AutoConfiguration(before = TaskSchedulingAutoConfiguration.class)
@ComponentScan(basePackages = "se.sundsvall.dept44.scheduling")
@EnableScheduling
@EnableSchedulerLock(defaultLockAtMostFor = "PT2M")
@EnableAspectJAutoProxy
class SchedulingConfiguration {

	/**
	 * Lock provider using {@link JdbcTemplateLockProvider}.
	 *
	 * @param  dataSource the data source
	 * @return            the lock provider
	 */
	@Bean
	Dept44ScheduledLockValidator dept44ScheduledLockValidator(final ConfigurableListableBeanFactory beanFactory, final ExtendedLockConfigurationExtractor lockConfigurationExtractor) {
		return new Dept44ScheduledLockValidator(beanFactory, lockConfigurationExtractor);
	}

	@Bean
	LockProvider lockProvider(final DataSource dataSource) {
		return new JdbcTemplateLockProvider(
			JdbcTemplateLockProvider.Configuration.builder()
				.usingDbTime()
				.withJdbcTemplate(new JdbcTemplate(dataSource))
				.build());
	}
}
