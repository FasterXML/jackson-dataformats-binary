package tools.jackson.dataformat.ion.dos;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.amazon.ion.IonReader;
import com.amazon.ion.IonSystem;
import com.amazon.ion.IonValue;
import com.amazon.ion.system.IonSystemBuilder;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;

import tools.jackson.databind.JsonNode;

import tools.jackson.dataformat.ion.IonFactory;
import tools.jackson.dataformat.ion.IonObjectMapper;
import tools.jackson.dataformat.ion.ionvalue.IonValueModule;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    // Field name as the first one, after another one, and nested; with all kinds of values
    private final static String[] NAME_DOCS = {
            "{%s:1}", "{%s:abc}", "{%s:\"abc\"}", "{%s:[1]}", "{%s:{a:1}}", "{%s:null}",
            "{a:1,%s:1}", "{a:1,%s:abc}", "{a:1,%s:[1]}", "{a:1,%s:{a:1}}", "{a:1,%s:null}",
            "[{a:{b:1,%s:1}}]", "[{a:{b:1,%s:{a:1}}}]"
    };

    private final static String STRING_MESSAGE = "String value length (" + (MAX_STRING + 1)
            + ") exceeds the maximum allowed (" + MAX_STRING;
    private final static String NAME_MESSAGE = "Name length (" + (MAX_NAME + 1)
            + ") exceeds the maximum allowed (" + MAX_NAME;

    private final IonSystem ION_SYSTEM = IonSystemBuilder.standard().build();

    private final IonFactory CONSTRAINED_FACTORY = _constrainedFactory();
    private final IonObjectMapper CONSTRAINED_MAPPER = IonObjectMapper.builder(CONSTRAINED_FACTORY)
            .build();
    // For `IonValue` binding: needs `IonValueModule`
    private final IonObjectMapper CONSTRAINED_VALUE_MAPPER = IonObjectMapper.builder(_constrainedFactory())
            .addModule(new IonValueModule())
            .build();

    // Symbols are exposed as Strings too
    @Test
    public void testLongStringAndSymbol() throws Exception
    {
        for (String format : new String[] { "\"%s\"", "%s" }) {
            for (JsonParser p : _parsers(String.format(format, STRING_AT_LIMIT))) {
                assertEquals(JsonToken.VALUE_STRING, p.nextToken());
                assertEquals(STRING_AT_LIMIT, p.getString());
                assertEquals(MAX_STRING, p.getStringLength());
            }
            for (JsonParser p : _parsers(String.format(format, STRING_OVER_LIMIT))) {
                assertEquals(JsonToken.VALUE_STRING, p.nextToken());
                _verifyFails(STRING_MESSAGE, p::getString);
                _verifyFails(STRING_MESSAGE, p::getStringCharacters);
                _verifyFails(STRING_MESSAGE, p::getStringLength);
                _verifyFails(STRING_MESSAGE, p::getValueAsString);
            }
        }
    }

    @Test
    public void testLongName() throws Exception
    {
        for (String format : NAME_DOCS) {
            for (JsonParser p : _parsers(String.format(format, NAME_AT_LIMIT))) {
                _readAll(p);
            }
            for (JsonParser p : _parsers(String.format(format, NAME_OVER_LIMIT))) {
                _verifyFails(NAME_MESSAGE, () -> _readAll(p));
            }
        }
    }

    // Skipped String and Symbol values are not checked; field names always are
    @Test
    public void testSkipChildren() throws Exception
    {
        for (JsonParser p : _parsers("{a:\"" + STRING_OVER_LIMIT + "\",b:[" + STRING_OVER_LIMIT + "]}")) {
            p.nextToken();
            assertEquals(JsonToken.END_OBJECT, p.skipChildren().currentToken());
        }
        for (JsonParser p : _parsers("{a:1," + NAME_OVER_LIMIT + ":1}")) {
            p.nextToken();
            _verifyFails(NAME_MESSAGE, p::skipChildren);
        }
    }

    // Default limit applies if nothing configured
    @Test
    public void testDefaultNameLimit() throws Exception
    {
        final int limit = StreamReadConstraints.DEFAULT_MAX_NAME_LEN;
        final IonObjectMapper mapper = IonObjectMapper.builderForTextualWriters().build();
        final String name = _text(limit);
        assertEquals(name, mapper.readTree("{" + name + ":1}").propertyNames().iterator().next());
        _verifyFails("Name length (" + (limit + 1) + ") exceeds the maximum allowed (" + limit,
                () -> mapper.readTree("{" + name + "x:1}"));
    }

    @Test
    public void testDatabind() throws Exception
    {
        for (Class<?> type : new Class<?>[] { JsonNode.class, Map.class }) {
            _verifyReadFails(STRING_MESSAGE, CONSTRAINED_MAPPER, "{a:\"" + STRING_OVER_LIMIT + "\"}", type);
            _verifyReadFails(NAME_MESSAGE, CONSTRAINED_MAPPER, "{" + NAME_OVER_LIMIT + ":1}", type);
        }
    }

    // `IonValue`s are copied from `IonReader`, not via `nextToken()` / `getString()`
    @Test
    public void testLongTextAsIonValue() throws Exception
    {
        for (String format : new String[] { "%s", "[abc,%s]", "{a:%s}", "{a:[{b:1,c:%s}]}" }) {
            for (String text : new String[] { "\"" + STRING_OVER_LIMIT + "\"", STRING_OVER_LIMIT }) {
                _verifyReadFails(STRING_MESSAGE, CONSTRAINED_VALUE_MAPPER, String.format(format, text), IonValue.class);
            }
        }
        for (String format : NAME_DOCS) {
            _verifyReadFails(NAME_MESSAGE, CONSTRAINED_VALUE_MAPPER, String.format(format, NAME_OVER_LIMIT), IonValue.class);
        }
    }

    @Test
    public void testIonValueWithinLimits() throws Exception
    {
        for (String text : new String[] {
                "\"" + STRING_AT_LIMIT + "\"", STRING_AT_LIMIT, "ann1::ann2::\"abc\"", "ann::abc",
                "null.string", "null.symbol", "ann::null.string", "\"\"", "''", "$0"
        }) {
            for (String doc : new String[] {
                    text, "[" + text + "]", "{" + NAME_AT_LIMIT + ":" + text + "}",
                    "{a:[{b:" + text + ",c:ann::1}, " + text + "]}", "{$0:" + text + "}"
            }) {
                for (byte[] encoded : _docs(doc)) {
                    assertEquals(ION_SYSTEM.singleValue(doc),
                            CONSTRAINED_VALUE_MAPPER.readValue(encoded, IonValue.class));
                }
            }
        }
    }

    /*
    /**********************************************************
    /* Helper methods
    /**********************************************************
     */

    private void _readAll(JsonParser p) throws Exception {
        while (p.nextToken() != null) { }
    }

    private void _verifyReadFails(String message, IonObjectMapper mapper, String doc, Class<?> type) {
        for (byte[] encoded : _docs(doc)) {
            _verifyFails(message, () -> mapper.readValue(encoded, type));
        }
    }

    private void _verifyFails(String message, Executable read) {
        final StreamConstraintsException e = assertThrows(StreamConstraintsException.class, read);
        assertTrue(e.getMessage().contains(message), "Unexpected message: " + e.getMessage());
    }

    // Parsers for all kinds of input
    private JsonParser[] _parsers(String doc) throws Exception
    {
        final byte[][] docs = _docs(doc);
        return new JsonParser[] {
                CONSTRAINED_FACTORY.createParser(ObjectReadContext.empty(), docs[0]),
                CONSTRAINED_FACTORY.createParser(ObjectReadContext.empty(), docs[1]),
                CONSTRAINED_FACTORY.createParser(ObjectReadContext.empty(), ION_SYSTEM.newReader(doc)),
                CONSTRAINED_FACTORY.createParser(ObjectReadContext.empty(), ION_SYSTEM.singleValue(doc))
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

    private static String _text(int length) {
        final StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            sb.append((char) ('a' + sb.length() % 26));
        }
        return sb.toString();
    }
}
