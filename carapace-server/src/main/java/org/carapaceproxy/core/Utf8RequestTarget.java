/*
 Licensed to Diennea S.r.l. under one
 or more contributor license agreements. See the NOTICE file
 distributed with this work for additional information
 regarding copyright ownership. Diennea S.r.l. licenses this file
 to you under the Apache License, Version 2.0 (the
 "License"); you may not use this file except in compliance
 with the License.  You may obtain a copy of the License at

 http://www.apache.org/licenses/LICENSE-2.0

 Unless required by applicable law or agreed to in writing,
 software distributed under the License is distributed on an
 "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 KIND, either express or implied.  See the License for the
 specific language governing permissions and limitations
 under the License.

 */
package org.carapaceproxy.core;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * Lets an HTTP/1.1 backend receive the request target with the bytes the client sent.
 * <p>
 * The request line is read one byte per char, while the HTTP/1.1 encoder writes the target as UTF-8: without this, a raw non-ASCII
 * byte would reach the backend encoded twice. HTTP/2 needs nothing, as its encoder writes one byte per char.
 */
@ChannelHandler.Sharable
final class Utf8RequestTarget extends ChannelOutboundHandlerAdapter {

    private static final String NAME = "carapace.utf8RequestTarget";
    private static final Utf8RequestTarget INSTANCE = new Utf8RequestTarget();
    private static final HexFormat UPPERCASE_HEX = HexFormat.of().withUpperCase();

    private Utf8RequestTarget() {
    }

    static void addTo(final Channel channel) {
        final ChannelPipeline pipeline = channel.pipeline();
        // looked up by type, as the H2C upgrade names the codec differently; pooled connections keep the handler; HTTP/2 streams have no HTTP/1.1 codec
        final ChannelHandlerContext codec = pipeline.context(HttpClientCodec.class);
        if (codec != null && pipeline.get(NAME) == null) {
            pipeline.addAfter(codec.name(), NAME, INSTANCE);
        }
    }

    @Override
    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
        if (msg instanceof HttpRequest request) {
            request.setUri(toEncodable(request.uri()));
        }
        super.write(ctx, msg, promise);
    }

    static String toEncodable(final String target) {
        int i = 0;
        while (i < target.length() && target.charAt(i) < 0x80) {
            i++;
        }
        if (i == target.length()) {
            return target;
        }
        final ByteBuffer in = ByteBuffer.wrap(target.getBytes(StandardCharsets.ISO_8859_1));
        final CharBuffer decoded = CharBuffer.allocate(target.length());
        final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        final StringBuilder encodable = new StringBuilder(target.length());
        while (true) {
            final CoderResult result = decoder.decode(in, decoded, true);
            encodable.append(decoded.flip());
            decoded.clear();
            if (!result.isMalformed()) {
                return encodable.toString();
            }
            // not UTF-8, so it cannot be written raw: percent-encoding keeps the bytes
            for (int k = 0; k < result.length(); k++) {
                UPPERCASE_HEX.toHexDigits(encodable.append('%'), in.get());
            }
        }
    }
}
