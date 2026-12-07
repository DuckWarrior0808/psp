package lt.vu.glamm.server;

import java.util.Map;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration
@Profile("postgres")
@EnableScheduling
@EnableWebSocket
class LiveUpdatesConfiguration implements WebSocketConfigurer {
    private final AuthService auth;
    private final LiveUpdatesHandler handler;

    LiveUpdatesConfiguration(AuthService auth, LiveUpdatesHandler handler) {
        this.auth = auth;
        this.handler = handler;
    }

    @org.springframework.context.annotation.Bean
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler fxScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("glamm-fx-");
        return scheduler;
    }

    @org.springframework.context.annotation.Bean
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("glamm-updates-");
        return scheduler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/v1/events").addInterceptors(new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler webSocketHandler, Map<String, Object> attributes) {
                String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                if (auth.authenticate(authorization) == null) {
                    response.setStatusCode(HttpStatus.UNAUTHORIZED);
                    response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                    return false;
                }
                attributes.put(HttpHeaders.AUTHORIZATION, authorization);
                return true;
            }

            @Override
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler webSocketHandler, Exception exception) {}
        });
    }
}

