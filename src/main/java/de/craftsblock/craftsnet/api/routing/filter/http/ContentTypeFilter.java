package de.craftsblock.craftsnet.api.routing.filter.http;

import de.craftsblock.craftsnet.api.http.HttpExchange;
import de.craftsblock.craftsnet.api.http.Request;
import de.craftsblock.craftsnet.api.routing.filter.FilterChain;
import de.craftsblock.craftsnet.api.routing.filter.ValueFilter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;

public final class ContentTypeFilter extends ValueFilter<HttpExchange, HashSet<String>> {

    private ContentTypeFilter(@NotNull List<String> value) {
        super(new HashSet<>(
                value.stream()
                        .map(type -> type.split(";", 2)[0]
                                .trim()
                                .toLowerCase(Locale.ROOT))
                        .toList()
        ));
    }

    @Override
    public @Nullable Object filter(@NotNull HttpExchange exchange, @NotNull FilterChain<HttpExchange> chain) {
        final Request request = exchange.request();
        final String contentType = request.getContentType();

        if (contentType == null) {
            return null;
        }

        final String mediaType = contentType
                .split(";", 2)[0]
                .trim()
                .toLowerCase(Locale.ROOT);

        if (getValue().contains(mediaType)) {
            return chain.nextFilter(exchange);
        }

        return null;
    }

    public static @NotNull ContentTypeFilter of(@NotNull String @NotNull ... contentTypes) {
        return of(List.of(contentTypes));
    }

    public static @NotNull ContentTypeFilter of(@NotNull List<@NotNull String> contentTypes) {
        return new ContentTypeFilter(contentTypes);
    }

}
