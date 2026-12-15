package dev.mahindra.tenantforge.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import dev.mahindra.tenantforge.tenancy.Plan;

/** The limiter's outage behaviour: with Redis unreachable it fails open instead of failing every request. */
class TokenBucketRateLimiterTest {

    private LettuceConnectionFactory unreachable;

    @BeforeEach
    void connectToNothing() {
        // port 1 on loopback: nothing listens there, so every command fails fast with a connection error
        unreachable = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build());
        unreachable.afterPropertiesSet();
    }

    @AfterEach
    void close() {
        unreachable.destroy();
    }

    @Test
    void redisOutageAllowsTheRequestWithAFullBucketReported() {
        StringRedisTemplate redis = new StringRedisTemplate(unreachable);
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(redis);

        TokenBucketRateLimiter.Decision decision = limiter.tryAcquire(UUID.randomUUID(), new Plan("free", 5, 10, false));

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(10);
    }

    @Test
    void retryAfterIsNeverZeroSeconds() {
        assertThat(new TokenBucketRateLimiter.Decision(false, 0, 0).retryAfterSeconds()).isEqualTo(1);
        assertThat(new TokenBucketRateLimiter.Decision(false, 1001, 0).retryAfterSeconds()).isEqualTo(2);
    }

    @Test
    void bucketsAreKeyedPerTenant() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        assertThat(TokenBucketRateLimiter.key(a)).isNotEqualTo(TokenBucketRateLimiter.key(b)).contains(a.toString());
    }
}
