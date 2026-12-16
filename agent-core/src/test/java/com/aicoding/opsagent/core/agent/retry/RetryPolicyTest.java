package com.aicoding.opsagent.core.agent.retry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {

    @Test
    void retriesTimeoutAndIoErrors() {
        assertThat(RetryPolicy.isRetryable(new RuntimeException(new SocketTimeoutException("timeout")))).isTrue();
        assertThat(RetryPolicy.isRetryable(new RuntimeException(new IOException("connection reset")))).isTrue();
    }

    @Test
    void doesNotRetryIllegalArgument() {
        assertThat(RetryPolicy.isRetryable(new IllegalArgumentException("bad argument"))).isFalse();
    }

    @Test
    void traversesNestedCauses() {
        RuntimeException outer = new RuntimeException(
                new RuntimeException(new SocketTimeoutException("timeout")));

        assertThat(RetryPolicy.isRetryable(outer)).isTrue();
    }
}
