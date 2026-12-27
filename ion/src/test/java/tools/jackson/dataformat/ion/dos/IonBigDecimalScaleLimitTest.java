package tools.jackson.dataformat.ion.dos;

import java.math.BigDecimal;
import java.math.BigInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;

import tools.jackson.dataformat.ion.IonFactory;
import tools.jackson.dataformat.ion.IonObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// [dataformats-binary#940]: `StreamReadConstraints.maxBigDecimalScale`
public class IonBigDecimalScaleLimitTest
{
    private final static int MAX_SCALE = 100;

    private final static BigDecimal[] WITHIN_LIMIT = {
            new BigDecimal("0.25"), new BigDecimal("1E+100"), new BigDecimal("1E-100")
    };

    private final static BigDecimal[] OVER_LIMIT = {
            new BigDecimal("1E+101"), new BigDecimal("1E-101"),
            new BigDecimal("1E+10000000"), new BigDecimal("12345678901234567890E-10000000"),
            new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE)
    };

    private final IonObjectMapper MAPPER = IonObjectMapper
            .builderForBinaryWriters().build();

    private final IonObjectMapper LIMITED_MAPPER = IonObjectMapper.builder(IonFactory.builderForBinaryWriters()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxBigDecimalScale(MAX_SCALE).build())
            .build()).build();

    @Test
    public void unlimitedByDefault() throws Exception
    {
        for (BigDecimal value : OVER_LIMIT) {
            try (JsonParser p = MAPPER.createParser(MAPPER.writeValueAsBytes(value))) {
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                _verifyWithinLimit(p, value);
            }
        }
    }

    @Test
    public void withinLimit() throws Exception
    {
        for (BigDecimal value : WITHIN_LIMIT) {
            try (JsonParser p = LIMITED_MAPPER.createParser(MAPPER.writeValueAsBytes(value))) {
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                _verifyWithinLimit(p, value);
            }
        }
    }

    @Test
    public void overLimit() throws Exception
    {
        for (BigDecimal value : OVER_LIMIT) {
            try (JsonParser p = LIMITED_MAPPER.createParser(MAPPER.writeValueAsBytes(value))) {
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                _verifyOverLimit(p, value);
                assertNull(p.nextToken());
            }
        }
    }

    @Test
    public void overLimitSkipped() throws Exception
    {
        for (BigDecimal value : OVER_LIMIT) {
            final byte[] doc = MAPPER.writeValueAsBytes(new Object[] { value, 42 });
            try (JsonParser p = LIMITED_MAPPER.createParser(doc)) {
                assertEquals(JsonToken.START_ARRAY, p.nextToken());
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
                assertEquals(42, p.getIntValue());
                assertEquals(JsonToken.END_ARRAY, p.nextToken());
            }
        }
    }

    private void _verifyWithinLimit(JsonParser p, BigDecimal value)
    {
        assertEquals(value, p.getNumberValue());
        assertEquals(value, p.getNumberValueExact());
        assertEquals(value, p.getNumberValueDeferred());
        assertEquals(value, p.getDecimalValue());
    }

    private void _verifyOverLimit(JsonParser p, BigDecimal value)
    {
        _verifyScaleTooBig(p::getNumberValue, value);
        _verifyScaleTooBig(p::getNumberValueExact, value);
        _verifyScaleTooBig(p::getNumberValueDeferred, value);
        _verifyScaleTooBig(p::getDecimalValue, value);

        // But no failure if `BigDecimal` not exposed
        final String str = value.toString();
        assertEquals(str, p.getString());
        assertEquals(str, p.getValueAsString());
        assertEquals(str, new String(p.getStringCharacters(),
                p.getStringOffset(), p.getStringLength()));
        assertEquals(value.doubleValue(), p.getDoubleValue());
        // nor does access as other type remove the limit
        _verifyScaleTooBig(p::getDecimalValue, value);
    }

    private void _verifyScaleTooBig(Executable access, BigDecimal value)
    {
        StreamConstraintsException e = assertThrows(StreamConstraintsException.class, access);
        final String exp = "BigDecimal scale (%d) magnitude exceeds the maximum allowed (%d"
                .formatted(value.scale(), MAX_SCALE);
        assertTrue(e.getMessage().contains(exp),
                () -> "Expected message with \"" + exp + "\", got: " + e.getMessage());
    }
}
