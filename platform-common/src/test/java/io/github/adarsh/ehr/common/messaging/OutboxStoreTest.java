package io.github.adarsh.ehr.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxStoreTest {
    @Test void outboxCannotCommitSeparatelyFromBusinessTransaction() {
        var jdbc = mock(JdbcTemplate.class);
        var store = new OutboxStore(jdbc, new ObjectMapper());
        assertThatThrownBy(() -> store.enqueue(UUID.randomUUID(), "event", "value"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("transaction");
        verifyNoInteractions(jdbc);
    }

    @Test void retryDelayIsBoundedEvenAfterLongOutage() {
        assertThat(OutboxPublisher.retryDelaySeconds(0)).isEqualTo(1);
        assertThat(OutboxPublisher.retryDelaySeconds(4)).isEqualTo(16);
        assertThat(OutboxPublisher.retryDelaySeconds(10_000)).isEqualTo(60);
    }
}
