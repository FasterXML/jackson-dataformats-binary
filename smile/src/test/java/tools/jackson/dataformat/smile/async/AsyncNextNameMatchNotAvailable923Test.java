package tools.jackson.dataformat.smile.async;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.async.ByteArrayFeeder;
import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.Named;

import tools.jackson.dataformat.smile.SmileConstants;
import tools.jackson.dataformat.smile.SmileFactory;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that {@code nextNameMatch()} of non-blocking Smile parser does not report
 * {@code MATCH_END_OBJECT} when parser merely ran out of input: Object content
 * fed later must still be seen.
 * See [dataformats-binary#923] (and [core#1866] for JSON).
 */
public class AsyncNextNameMatchNotAvailable923Test extends AsyncTestBase
{
    private final SmileFactory F = new SmileFactory();

    private PropertyNameMatcher matcher() {
        return F.constructNameMatcher(List.of(Named.fromString("a"), Named.fromString("c")),
                true);
    }

    // Input ends right after the END_OBJECT of a nested Object: the enclosing
    // Object has not ended, so its remaining properties must be matched once
    // the rest is fed.
    @Test
    public void suspendedAfterNestedEndObject() throws Exception
    {
        final PropertyNameMatcher m = matcher();
        final byte[] doc = _smileDoc("{\"a\":{\"b\":1},\"c\":2}");
        final int cut = _indexOf(doc, SmileConstants.TOKEN_LITERAL_END_OBJECT) + 1;

        try (JsonParser p = F.createNonBlockingByteArrayParser(ObjectReadContext.empty())) {
            final ByteArrayFeeder feeder = (ByteArrayFeeder) p.nonBlockingInputFeeder();
            feeder.feedInput(doc, 0, cut);

            assertToken(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(0, p.nextNameMatch(m));
            assertToken(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(PropertyNameMatcher.MATCH_UNKNOWN_NAME, p.nextNameMatch(m));
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertToken(JsonToken.END_OBJECT, p.nextToken());

            // Out of input, not out of Object:
            assertEquals(PropertyNameMatcher.MATCH_ODD_TOKEN, p.nextNameMatch(m));
            assertTrue(feeder.needMoreInput());

            feeder.feedInput(doc, cut, doc.length);
            assertEquals(1, p.nextNameMatch(m));
            assertEquals("c", p.currentName());
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertEquals(2, p.getIntValue());

            assertEquals(PropertyNameMatcher.MATCH_END_OBJECT, p.nextNameMatch(m));
            feeder.endOfInput();
            assertNull(p.nextToken());
        }
    }

    // Same, with input ending right after a scalar value
    @Test
    public void suspendedAfterValue() throws Exception
    {
        final PropertyNameMatcher m = matcher();
        final byte[] doc = _smileDoc("{\"a\":1,\"c\":2}");
        // Cut before the name-length byte preceding 'c'
        final int cut = _indexOf(doc, (byte) 'c') - 1;

        try (JsonParser p = F.createNonBlockingByteArrayParser(ObjectReadContext.empty())) {
            final ByteArrayFeeder feeder = (ByteArrayFeeder) p.nonBlockingInputFeeder();
            feeder.feedInput(doc, 0, cut);

            assertToken(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(0, p.nextNameMatch(m));
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());

            assertEquals(PropertyNameMatcher.MATCH_ODD_TOKEN, p.nextNameMatch(m));

            feeder.feedInput(doc, cut, doc.length);
            assertEquals(1, p.nextNameMatch(m));
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertEquals(2, p.getIntValue());
            assertEquals(PropertyNameMatcher.MATCH_END_OBJECT, p.nextNameMatch(m));
        }
    }

    // Mid-token suspension: must keep reporting `NOT_AVAILABLE` / `MATCH_ODD_TOKEN`
    @Test
    public void suspendedWithinName() throws Exception
    {
        final PropertyNameMatcher m = matcher();
        final byte[] doc = _smileDoc("{\"a\":1,\"c\":2}");
        // Cut between the name-length byte and 'c'
        final int cut = _indexOf(doc, (byte) 'c');

        try (JsonParser p = F.createNonBlockingByteArrayParser(ObjectReadContext.empty())) {
            final ByteArrayFeeder feeder = (ByteArrayFeeder) p.nonBlockingInputFeeder();
            feeder.feedInput(doc, 0, cut);

            assertToken(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(0, p.nextNameMatch(m));
            assertToken(JsonToken.VALUE_NUMBER_INT, p.nextToken());

            assertEquals(PropertyNameMatcher.MATCH_ODD_TOKEN, p.nextNameMatch(m));
            assertToken(JsonToken.NOT_AVAILABLE, p.currentToken());

            feeder.feedInput(doc, cut, doc.length);
            assertEquals(1, p.nextNameMatch(m));
            assertEquals(PropertyNameMatcher.MATCH_ODD_TOKEN, p.nextNameMatch(m));
        }
    }

    private static int _indexOf(byte[] doc, byte b) {
        for (int i = 0; i < doc.length; ++i) {
            if (doc[i] == b) {
                return i;
            }
        }
        fail("Byte 0x"+Integer.toHexString(b & 0xFF)+" not found in document");
        return -1;
    }
}
