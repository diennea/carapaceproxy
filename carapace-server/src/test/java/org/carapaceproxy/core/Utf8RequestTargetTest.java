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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * The request line arrives one byte per char; the HTTP/1.1 encoder writes the target as UTF-8.
 */
public class Utf8RequestTargetTest {

    @Test
    public void asciiIsLeftAlone() {
        final String target = "/a%C3%A9?x=%2&y=[]";
        assertSame(target, Utf8RequestTarget.toEncodable(target));
    }

    @Test
    public void utf8IsWrittenBackAsTheSameBytes() {
        assertSameBytes("/caf\u00C3\u00A9?q=\u00E2\u0082\u00AC");
        assertSameBytes("/a\u00C4\u0085");
        assertSameBytes("/\u00F0\u009F\u0098\u0080");
    }

    @Test
    public void bytesThatAreNotUtf8ArePercentEncoded() {
        assertEquals("/a%E9b", Utf8RequestTarget.toEncodable("/a\u00E9b"));
        assertEquals("/a%85", Utf8RequestTarget.toEncodable("/a\u0085"));
        // a truncated sequence, followed by a valid character
        assertEquals("/%C3\u00E9", Utf8RequestTarget.toEncodable("/\u00C3\u00C3\u00A9"));
        // an overlong encoding of "/"
        assertEquals("/%C0%AF", Utf8RequestTarget.toEncodable("/\u00C0\u00AF"));
    }

    private static void assertSameBytes(final String latin1) {
        final byte[] written = Utf8RequestTarget.toEncodable(latin1).getBytes(StandardCharsets.UTF_8);
        assertEquals(latin1, new String(written, StandardCharsets.ISO_8859_1));
    }
}
