package studymate.evaluation;

import java.io.IOException;
import java.util.function.Consumer;

import io.opentelemetry.common.ComponentLoader;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.HttpResponse;
import io.opentelemetry.sdk.common.export.HttpSender;
import io.opentelemetry.sdk.common.export.HttpSenderProvider;
import io.opentelemetry.sdk.common.export.MessageWriter;

final class KumaHttpAcknowledgement implements ComponentLoader {
    private final ComponentLoader defaults = ComponentLoader.forClassLoader(getClass().getClassLoader());

    @Override
    public <T> Iterable<T> load(Class<T> componentType) {
        if (componentType != HttpSenderProvider.class) {
            return defaults.load(componentType);
        }
        return ComponentLoader.loadList(defaults, HttpSenderProvider.class).stream()
                .map(delegate -> (HttpSenderProvider) config -> verify(delegate.createSender(config)))
                .map(componentType::cast)
                .toList();
    }

    private static HttpSender verify(HttpSender sender) {
        return new HttpSender() {
            @Override
            public void send(MessageWriter message, Consumer<HttpResponse> success, Consumer<Throwable> failure) {
                sender.send(message, response -> {
                    // KUMA 0.3.10 sends an empty protobuf on full acceptance and a
                    // nonempty partial_success response if any spans were rejected.
                    boolean accepted;
                    try {
                        byte[] body = response.getResponseBody();
                        accepted = response.getStatusCode() == 200 && body != null && body.length == 0;
                    } catch (RuntimeException error) {
                        accepted = false;
                    }
                    if (accepted) {
                        success.accept(response);
                    } else {
                        failure.accept(new IOException("KUMA did not acknowledge the full trace export."));
                    }
                }, error -> failure.accept(new IOException("KUMA trace transport failed.")));
            }

            @Override
            public CompletableResultCode shutdown() {
                return sender.shutdown();
            }
        };
    }
}
