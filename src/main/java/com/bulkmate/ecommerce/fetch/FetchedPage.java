package com.bulkmate.ecommerce.fetch;

import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

public record FetchedPage(URI finalUri, int status, String contentType, byte[] body, Charset charset, List<URI> redirectChain) {
    public String text() {
        return new String(body, charset == null ? StandardCharsets.UTF_8 : charset);
    }
}
