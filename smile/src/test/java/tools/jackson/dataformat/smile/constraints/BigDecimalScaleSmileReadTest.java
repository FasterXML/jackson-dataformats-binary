package tools.jackson.dataformat.smile.constraints;

import java.math.BigDecimal;
import java.math.BigInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;

import tools.jackson.dataformat.smile.SmileFactory;
import tools.jackson.dataformat.smile.SmileMapper;
import tools.jackson.dataformat.smile.async.AsyncReaderWrapper;
import tools.jackson.dataformat.smile.async.AsyncTestBase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

// [dataformats-binary#940]: `StreamReadConstraints.maxBigDecimalScale`
public class BigDecimalScaleSmileReadTest extends AsyncTestBase
{
    private final static int MAX_SCALE = 100;

    private final static BigDecimal[] WITHIN_LIMIT = {
            new BigDecimal("0.25"), new BigDecimal("1E+100"), new BigDecimal("1E-100")
    };

    private final static BigDecimal[] OVER_LIMIT = {
            new BigDecimal("1E+101"), new BigDecimal("1E-101"),
            new BigDecimal("1E+10000000"), new BigDecimal("12345678901234567890E-10000000"),
            // Maximum scale Smile format supports
            new BigDecimal(BigInteger.ONE, (1 << 30) - 1)
    };

    private final SmileMapper MAPPER = new SmileMapper();

    private final SmileMapper LIMITED_MAPPER = new SmileMapper(SmileFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxBigDecimalScale(MAX_SCALE).build())
            .build());

    @Test
    public void unlimitedByDefault() throws Exception
    {
        _verifyAllWithinLimit(MAPPER, OVER_LIMIT);
    }

    @Test
    public void withinLimit() throws Exception
    {
        _verifyAllWithinLimit(LIMITED_MAPPER, WITHIN_LIMIT);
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

    @Test
    public void limitForNonBlocking() throws Exception
    {
        for (int bytesPerRead : new int[] { 1, 100 }) {
            for (BigDecimal value : WITHIN_LIMIT) {
                AsyncReaderWrapper r = asyncForBytes(LIMITED_MAPPER, bytesPerRead,
                        MAPPER.writeValueAsBytes(value), 0);
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, r.nextToken());
                _verifyWithinLimit(r.parser(), value);
                r.close();
            }
            for (BigDecimal value : OVER_LIMIT) {
                AsyncReaderWrapper r = asyncForBytes(LIMITED_MAPPER, bytesPerRead,
                        MAPPER.writeValueAsBytes(value), 0);
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, r.nextToken());
                _verifyOverLimit(r.parser(), value);
                assertNull(r.nextToken());
                r.close();
            }
        }
    }

    // Conversion from binary floating-point must not produce excessive scale
    @Test
    public void convertedWithinLimit() throws Exception
    {
        for (Number value : new Number[] { 0.1, 1.0e-20, 0.1f, 1.0e-30f }) {
            final byte[] doc = MAPPER.writeValueAsBytes(value);
            final BigDecimal exp = new BigDecimal(value.toString());
            try (JsonParser p = LIMITED_MAPPER.createParser(doc)) {
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                assertEquals(exp, p.getDecimalValue());
            }
            AsyncReaderWrapper r = asyncForBytes(LIMITED_MAPPER, 1, doc, 0);
            assertEquals(JsonToken.VALUE_NUMBER_FLOAT, r.nextToken());
            assertEquals(exp, r.parser().getDecimalValue());
            r.close();
        }
    }

    // Integral values to be converted from original, not derived `double`
    @Test
    public void integralConvertedAfterDoubleAccess() throws Exception
    {
        for (long value : new long[] { 255L, Long.MAX_VALUE }) {
            try (JsonParser p = MAPPER.createParser(MAPPER.writeValueAsBytes(value))) {
                assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
                assertEquals((double) value, p.getDoubleValue());
                assertEquals(BigDecimal.valueOf(value), p.getDecimalValue());
            }
        }
    }

    private void _verifyAllWithinLimit(SmileMapper mapper, BigDecimal[] values) throws Exception
    {
        for (BigDecimal value : values) {
            try (JsonParser p = mapper.createParser(MAPPER.writeValueAsBytes(value))) {
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                _verifyWithinLimit(p, value);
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

    private void _verifyOverLimit(JsonParser p, BigDecimal value) throws Exception
    {
        _verifyScaleTooBig(p::getNumberValue, value);
        _verifyScaleTooBig(p::getNumberValueExact, value);
        _verifyScaleTooBig(p::getNumberValueDeferred, value);
        _verifyScaleTooBig(p::getDecimalValue, value);

        // But no failure if `BigDecimal` not exposed
        final String str = value.toString();
        assertEquals(str, getAndVerifyText(p));
        assertEquals(str, p.getValueAsString());
        assertEquals(value.doubleValue(), p.getDoubleValue());
        // nor does access as other type remove the limit
        _verifyScaleTooBig(p::getDecimalValue, value);
    }

    private void _verifyScaleTooBig(Executable access, BigDecimal value)
    {
        StreamConstraintsException e = assertThrows(StreamConstraintsException.class, access);
        verifyException(e, "BigDecimal scale (%d) magnitude exceeds the maximum allowed (%d"
                .formatted(value.scale(), MAX_SCALE));
    }
}
