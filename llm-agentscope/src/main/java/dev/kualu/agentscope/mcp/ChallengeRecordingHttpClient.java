package dev.kualu.agentscope.mcp;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JDK {@link HttpClient} that remembers the last {@code 401}/{@code 403} it received.
 * The MCP SDK turns such a response into an opaque {@code "Failed to send message:
 * DummyEvent[...]"} with neither status nor headers (pinned by {@code SdkMcpProbeTest}),
 * so {@link SdkMcpSession} checks here whether a failed call was an auth challenge.
 */
final class ChallengeRecordingHttpClient extends HttpClient {

    /** One recorded challenge; {@code sequence} orders them so callers can ask "since when". */
    record Challenge(long sequence, int status, Map<String, String> headers) {
    }

    private final HttpClient delegate;
    private final AtomicLong sequence = new AtomicLong();
    private volatile Challenge last;

    private ChallengeRecordingHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    /** A builder for the SDK transport whose {@code build()} returns a recording client. */
    static Builder builder(ChallengeRecordingHttpClient[] built) {
        return new RecordingBuilder(HttpClient.newBuilder(), built);
    }

    /** Current position; pass it to {@link #challengeSince} after the call. */
    long mark() {
        return sequence.get();
    }

    /** The latest challenge recorded after {@code mark}, if any. */
    Optional<Challenge> challengeSince(long mark) {
        Challenge current = last;
        return current != null && current.sequence() > mark ? Optional.of(current) : Optional.empty();
    }

    private <T> HttpResponse.BodyHandler<T> recording(HttpResponse.BodyHandler<T> handler) {
        return info -> {
            int status = info.statusCode();
            if (status == 401 || status == 403) {
                Map<String, String> headers = new LinkedHashMap<>();
                info.headers().map().forEach((name, values) -> {
                    if (!values.isEmpty()) {
                        headers.put(name, values.getFirst());
                    }
                });
                last = new Challenge(sequence.incrementAndGet(), status, Map.copyOf(headers));
            }
            return handler.apply(info);
        };
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return delegate.send(request, recording(handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                            HttpResponse.BodyHandler<T> handler) {
        return delegate.sendAsync(request, recording(handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                            HttpResponse.BodyHandler<T> handler,
                                                            HttpResponse.PushPromiseHandler<T> pushes) {
        return delegate.sendAsync(request, recording(handler), pushes);
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return delegate.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return delegate.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return delegate.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return delegate.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return delegate.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return delegate.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return delegate.authenticator();
    }

    @Override
    public Version version() {
        return delegate.version();
    }

    @Override
    public Optional<Executor> executor() {
        return delegate.executor();
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        return delegate.awaitTermination(duration);
    }

    @Override
    public boolean isTerminated() {
        return delegate.isTerminated();
    }

    @Override
    public void shutdownNow() {
        delegate.shutdownNow();
    }

    @Override
    public void close() {
        delegate.close();
    }

    private static final class RecordingBuilder implements Builder {

        private final Builder delegate;
        private final ChallengeRecordingHttpClient[] built;

        RecordingBuilder(Builder delegate, ChallengeRecordingHttpClient[] built) {
            this.delegate = delegate;
            this.built = built;
        }

        @Override
        public Builder cookieHandler(CookieHandler cookieHandler) {
            delegate.cookieHandler(cookieHandler);
            return this;
        }

        @Override
        public Builder connectTimeout(Duration duration) {
            delegate.connectTimeout(duration);
            return this;
        }

        @Override
        public Builder sslContext(SSLContext sslContext) {
            delegate.sslContext(sslContext);
            return this;
        }

        @Override
        public Builder sslParameters(SSLParameters sslParameters) {
            delegate.sslParameters(sslParameters);
            return this;
        }

        @Override
        public Builder executor(Executor executor) {
            delegate.executor(executor);
            return this;
        }

        @Override
        public Builder followRedirects(Redirect policy) {
            delegate.followRedirects(policy);
            return this;
        }

        @Override
        public Builder version(Version version) {
            delegate.version(version);
            return this;
        }

        @Override
        public Builder priority(int priority) {
            delegate.priority(priority);
            return this;
        }

        @Override
        public Builder proxy(ProxySelector proxySelector) {
            delegate.proxy(proxySelector);
            return this;
        }

        @Override
        public Builder authenticator(Authenticator authenticator) {
            delegate.authenticator(authenticator);
            return this;
        }

        @Override
        public Builder localAddress(InetAddress localAddr) {
            delegate.localAddress(localAddr);
            return this;
        }

        @Override
        public HttpClient build() {
            ChallengeRecordingHttpClient client = new ChallengeRecordingHttpClient(delegate.build());
            built[0] = client;
            return client;
        }
    }
}
