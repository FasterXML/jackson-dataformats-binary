package tools.jackson.dataformat.cbor.parse;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.dataformat.cbor.CBORTestBase;

import static org.junit.jupiter.api.Assertions.*;

class TruncatedTag944Test extends CBORTestBase
{
    @Test
    void tagRequiresContent() {
        try (JsonParser p = cborParser(new byte[] { (byte) 0xc0 })) {
            assertThrows(UnexpectedEndOfInputException.class, p::nextToken);
        }
    }

    @Test
    void stackedTagsAfterCompleteValueRequireContent() {
        try (JsonParser p = cborParser(new byte[] { 1, (byte) 0xc1, (byte) 0xc2 }, true)) {
            assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertThrows(UnexpectedEndOfInputException.class, p::nextToken);
        }
    }

    @Test
    void completeTaggedValueAllowsEndOfInput() {
        try (JsonParser p = cborParser(new byte[] { (byte) 0xc1, 1 }, true)) {
            assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertNull(p.nextToken());
        }
    }
}
