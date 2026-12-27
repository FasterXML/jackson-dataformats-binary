package com.fasterxml.jackson.dataformat.ion.dos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.amazon.ion.IonReader;
import com.amazon.ion.IonSystem;
import com.amazon.ion.IonValue;
import com.amazon.ion.system.IonSystemBuilder;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;

import com.fasterxml.jackson.dataformat.ion.IonFactory;
import com.fasterxml.jackson.dataformat.ion.IonObjectMapper;
import com.fasterxml.jackson.dataformat.ion.ionvalue.IonValueMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link StreamReadConstraints#getMaxStringLength()} and
 * {@link StreamReadConstraints#getMaxNameLength()} are enforced by the Ion parser,
 * for textual and binary input, and for the Ion-specific {@link IonReader} /
 * {@link IonValue} entry points. See [dataformats-binary#358].
 */
public class LongTextIonReadTest
{
    // Different limits, to catch use of the wrong one
    private final static int MAX_STRING = 20;
    private final static int MAX_NAME = 10;

    private final static String STRING_AT_LIMIT = _text(MAX_STRING);
    private final static String STRING_OVER_LIMIT = _text(MAX_STRING + 1);
    private final static String NAME_AT_LIMIT = _text(MAX_NAME);
    private final static String NAME_OVER_LIMIT = _text(MAX_NAME + 1);

    private final static String STRING_MESSAGE = "String value length (" + (MAX_STRING + 1)
            + ") exceeds the maximum allowed (" + MAX_STRING;
    private final static String NAME_MESSAGE = "Name length (" + (MAX_NAME + 1)
            + ") exceeds the maximum allowed (" + MAX_NAME;

    private final IonSystem ION_SYSTEM = IonSystemBuilder.standard().build();

    private final IonFactory CONSTRAINED_FACTORY = _constrainedFactory();
    private final IonObjectMapper CONSTRAINED_MAPPER = IonObjectMapper.builder(CONSTRAINED_FACTORY)
            .build();
    // For `IonValue` binding: needs `IonValueModule`
    private final IonObjectMapper CONSTRAINED_VALUE_MAPPER = IonValueMapper.builder(_constrainedFactory())
            .build();

    /*
    /**********************************************************
    /* Test methods, streaming
    /**********************************************************
     */

    @Test
    public void testLongString() throws Exception {
        _verifyStringValue(_quoted(STRING_AT_LIMIT), _quoted(STRING_OVER_LIMIT));
    }

    // Symbols are exposed as Strings too
    @Test
    public void testLongSymbol() throws Exception {
        _verifyStringValue(STRING_AT_LIMIT, STRING_OVER_LIMIT);
    }

    @Test
    public void testLongName() throws Exception
    {
        // Both as the first field and after another one
        for (String first : new String[] { "", "a:1," }) {
            for (String value : new String[] { "1", "abc", "[1]", "{a:1}", "null" }) {
                for (JsonParser p : _parsers("{" + first + NAME_AT_LIMIT + ":" + value + "}")) {
                    _skipFirst(p, first);
                    assertToken(JsonToken.FIELD_NAME, p.nextToken());
                    assertEquals(NAME_AT_LIMIT, p.currentName());
                    p.close();
                }
                for (JsonParser p : _parsers("{" + first + NAME_OVER_LIMIT + ":" + value + "}")) {
                    _skipFirst(p, first);
                    _verifyFails(NAME_MESSAGE, p::nextToken);
                    p.close();
                }
            }
        }
    }

    // Skipped String and Symbol values are not checked; field names always are
    @Test
    public void testSkipChildren() throws Exception
    {
        for (JsonParser p : _parsers("{a:" + _quoted(STRING_OVER_LIMIT) + ",b:[" + STRING_OVER_LIMIT + "]}")) {
            assertToken(JsonToken.START_OBJECT, p.nextToken());
            p.skipChildren();
            assertToken(JsonToken.END_OBJECT, p.currentToken());
            assertNull(p.nextToken());
            p.close();
        }
        for (JsonParser p : _parsers("{a:1," + NAME_OVER_LIMIT + ":1}")) {
            assertToken(JsonToken.START_OBJECT, p.nextToken());
            _verifyFails(NAME_MESSAGE, p::skipChildren);
            p.close();
        }
    }

    // Default limit applies if nothing configured
    @Test
    public void testDefaultNameLimit() throws Exception
    {
        final int limit = StreamReadConstraints.DEFAULT_MAX_NAME_LEN;
        final IonObjectMapper mapper = IonObjectMapper.builderForTextualWriters().build();
        final String name = _text(limit);
        assertEquals(name, mapper.readTree("{" + name + ":1}").fieldNames().next());
        _verifyFails("Name length (" + (limit + 1) + ") exceeds the maximum allowed (" + limit,
                () -> mapper.readTree("{" + name + "x:1}"));
    }

    /*
    /**********************************************************
    /* Test methods, databind
    /**********************************************************
     */

    @Test
    public void testDatabind() throws Exception
    {
        for (byte[] doc : _docs("{a:" + _quoted(STRING_OVER_LIMIT) + "}")) {
            _verifyFails(STRING_MESSAGE, () -> CONSTRAINED_MAPPER.readTree(doc));
            _verifyFails(STRING_MESSAGE, () -> CONSTRAINED_MAPPER.readValue(doc, Map.class));
        }
        for (byte[] doc : _docs("{" + NAME_OVER_LIMIT + ":1}")) {
            _verifyFails(NAME_MESSAGE, () -> CONSTRAINED_MAPPER.readTree(doc));
            _verifyFails(NAME_MESSAGE, () -> CONSTRAINED_MAPPER.readValue(doc, Map.class));
        }
    }

    // `IonValue`s are copied from `IonReader`, not via `nextToken()` / `getText()`
    @Test
    public void testLongTextAsIonValue() throws Exception
    {
        for (String text : new String[] { _quoted(STRING_OVER_LIMIT), STRING_OVER_LIMIT }) {
            for (String doc : new String[] { text, "[abc," + text + "]", "{a:" + text + "}", "{a:[{b:1,c:" + text + "}]}" }) {
                _verifyIonValueFails(STRING_MESSAGE, doc);
            }
        }
        for (String value : new String[] { "1", "abc", "\"abc\"", "[1]", "{a:1}", "null" }) {
            _verifyIonValueFails(NAME_MESSAGE, "{" + NAME_OVER_LIMIT + ":" + value + "}");
            _verifyIonValueFails(NAME_MESSAGE, "{a:1," + NAME_OVER_LIMIT + ":" + value + "}");
            _verifyIonValueFails(NAME_MESSAGE, "[{a:{b:1," + NAME_OVER_LIMIT + ":" + value + "}}]");
        }
    }

    @Test
    public void testIonValueWithinLimits() throws Exception
    {
        for (String text : new String[] {
                _quoted(STRING_AT_LIMIT), STRING_AT_LIMIT, "ann1::ann2::\"abc\"", "ann::abc",
                "null.string", "null.symbol", "ann::null.string", "\"\"", "''", "$0"
        }) {
            for (String doc : new String[] {
                    text, "[" + text + "]", "{" + NAME_AT_LIMIT + ":" + text + "}",
                    "{a:[{b:" + text + ",c:ann::1}, " + text + "]}", "{$0:" + text + "}"
            }) {
                final IonValue exp = ION_SYSTEM.singleValue(doc);
                for (byte[] encoded : _docs(doc)) {
                    assertEquals(exp, CONSTRAINED_VALUE_MAPPER.readValue(encoded, IonValue.class));
                }
            }
        }
    }

    /*
    /**********************************************************
    /* Helper methods
    /**********************************************************
     */

    private void _verifyStringValue(String atLimit, String overLimit) throws Exception
    {
        for (JsonParser p : _parsers("[" + atLimit + "]")) {
            assertToken(JsonToken.START_ARRAY, p.nextToken());
            assertToken(JsonToken.VALUE_STRING, p.nextToken());
            assertEquals(STRING_AT_LIMIT, p.getText());
            assertEquals(MAX_STRING, p.getTextLength());
            assertToken(JsonToken.END_ARRAY, p.nextToken());
            assertNull(p.nextToken());
            p.close();
        }
        for (JsonParser p : _parsers("[" + overLimit + "]")) {
            assertToken(JsonToken.START_ARRAY, p.nextToken());
            assertToken(JsonToken.VALUE_STRING, p.nextToken());
            _verifyFails(STRING_MESSAGE, p::getText);
            _verifyFails(STRING_MESSAGE, p::getTextCharacters);
            _verifyFails(STRING_MESSAGE, p::getTextLength);
            _verifyFails(STRING_MESSAGE, p::getValueAsString);
            p.close();
        }
    }

    private void _skipFirst(JsonParser p, String first) throws IOException
    {
        assertToken(JsonToken.START_OBJECT, p.nextToken());
        if (!first.isEmpty()) {
            assertToken(JsonToken.FIELD_NAME, p.nextToken());
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());
        }
    }

    private void _verifyIonValueFails(String message, String doc) throws Exception {
        for (byte[] encoded : _docs(doc)) {
            _verifyFails(message, () -> CONSTRAINED_VALUE_MAPPER.readValue(encoded, IonValue.class));
        }
    }

    private void _verifyFails(String message, Executable read) {
        final StreamConstraintsException e = assertThrows(StreamConstraintsException.class, read);
        assertTrue(e.getMessage().contains(message), "Unexpected message: " + e.getMessage());
    }

    // Parsers for all kinds of input
    private JsonParser[] _parsers(String doc) throws IOException
    {
        final byte[][] docs = _docs(doc);
        return new JsonParser[] {
                CONSTRAINED_FACTORY.createParser(docs[0]),
                CONSTRAINED_FACTORY.createParser(docs[1]),
                CONSTRAINED_FACTORY.createParser(ION_SYSTEM.newReader(doc)),
                CONSTRAINED_FACTORY.createParser(ION_SYSTEM.singleValue(doc))
        };
    }

    // Textual and binary encoding of given document
    private byte[][] _docs(String doc) {
        return new byte[][] {
                doc.getBytes(StandardCharsets.UTF_8),
                ION_SYSTEM.getLoader().load(doc).getBytes()
        };
    }

    private IonFactory _constrainedFactory() {
        return IonFactory.builderForTextualWriters()
                .ionSystem(ION_SYSTEM)
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxStringLength(MAX_STRING)
                        .maxNameLength(MAX_NAME)
                        .build())
                .build();
    }

    private static void assertToken(JsonToken exp, JsonToken act) {
        assertEquals(exp, act);
    }

    private static String _quoted(String text) {
        return "\"" + text + "\"";
    }

    private static String _text(int length) {
        final StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            sb.append((char) ('a' + sb.length() % 26));
        }
        return sb.toString();
    }
}
