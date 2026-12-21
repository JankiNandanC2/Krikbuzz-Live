package com.krikbuzz.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.ws.RealtimeHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Optional Redis Pub/Sub bridge (G1) activated when REDIS_ENABLED=true.
 * Fans out WebSocket messages across multiple Spring Boot instances.
 */
@Configuration
@ConditionalOnProperty(name = "krikbuzz.redis.enabled", havingValue = "true")
public class RedisConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    public RedisMessageListenerContainer redisListenerContainer(
            RedisConnectionFactory factory,
            RealtimeHub realtimeHub,
            ObjectMapper mapper) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        MessageListener listener = (message, pattern) -> {
            try {
                String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                String matchId = channel.replace(RealtimeHub.REDIS_CHANNEL_PREFIX, "");
                Integer seq = null;
                JsonNode node = mapper.readTree(body);
                if ("ball".equals(node.path("type").asText()) && node.has("seq")) {
                    seq = node.get("seq").asInt();
                }
                realtimeHub.deliverLocal(matchId, body, seq);
            } catch (Exception e) {
                log.warn("Redis subscriber parse error: {}", e.getMessage());
            }
        };
        container.addMessageListener(listener, new PatternTopic(RealtimeHub.REDIS_CHANNEL_PREFIX + "*"));
        log.info("Redis Pub/Sub enabled on pattern {}*", RealtimeHub.REDIS_CHANNEL_PREFIX);
        return container;
    }
}
