package com.adeeshalytics.settlement;

import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.*;
import org.springframework.dao.*;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.*;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.*;

/**
 * Spring Kafka's default is to retry quickly and then skip the message. Here no message is ever skipped:
 * an invalid one goes to the dead-letter topic at once, an unexpected error does so after three retries,
 * and while the database is unreachable the consumer keeps trying, because the message is not at fault.
 */
@Configuration
class FailureHandling {
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> kafka) {
        // A partition of -1 lets Kafka choose. If this send fails, the message is not marked as handled and is tried again.
        var deadLetters = new DeadLetterPublishingRecoverer(kafka, (message, exception) -> new TopicPartition("executions.DLT", -1));

        var retries = new ExponentialBackOffWithMaxRetries(3); // after 1, 2 and 4 seconds
        retries.setInitialInterval(1_000);
        retries.setMultiplier(2);

        var untilAvailable = new ExponentialBackOff(1_000, 2);
        untilAvailable.setMaxInterval(10_000); // and no limit on the number of attempts

        var handler = new DefaultErrorHandler(deadLetters, retries);
        handler.addNotRetryableExceptions(InvalidEventException.class);
        handler.setBackOffFunction((message, exception) -> databaseUnavailable(exception) ? untilAvailable : null); // null means the default above
        return handler;
    }

    static boolean databaseUnavailable(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause())
            if (cause instanceof TransactionException || cause instanceof DataAccessResourceFailureException
                    || cause instanceof TransientDataAccessException || cause instanceof RecoverableDataAccessException) return true;
        return false;
    }
}
