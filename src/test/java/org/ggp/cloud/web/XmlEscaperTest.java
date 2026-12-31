package org.ggp.cloud.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class XmlEscaperTest {
    @Test
    void escapesXmlSpecialCharactersAndHandlesNull() {
        assertEquals("", XmlEscaper.escape(null));
        assertEquals("", XmlEscaper.escape(""));
        assertEquals("a &amp; b &lt;c&gt; &quot;d&quot; &apos;e&apos;", XmlEscaper.escape("a & b <c> \"d\" 'e'"));
        assertEquals("plain-123", XmlEscaper.escape("plain-123"));
    }
}
