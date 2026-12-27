package tools.jackson.dataformat.avro.constraints;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;

import tools.jackson.dataformat.avro.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

// [dataformats-binary#940]: `StreamReadConstraints.maxBigDecimalScale`
public class AvroBigDecimalScaleLimitTest extends AvroTestBase
{
    private final static int MAX_SCALE = 100;

    private final AvroMapper MAPPER = new AvroMapper();

    private final static StreamReadConstraints LIMITED = StreamReadConstraints.builder()
            .maxBigDecimalScale(MAX_SCALE).build();

    // Need to test both native and Apache-lib backed decoders
    private final AvroMapper[] LIMITED_MAPPERS = {
            new AvroMapper(AvroFactory.builder().streamReadConstraints(LIMITED).build()),
            new AvroMapper(AvroFactory.builderWithApacheDecoder()
                    .streamReadConstraints(LIMITED).build())
    };

    @Test
    public void unlimitedByDefault() throws Exception
    {
        _verify(MAPPER, new BigDecimal("1E-101"), false);
    }

    @Test
    public void withinLimit() throws Exception
    {
        for (AvroMapper mapper : LIMITED_MAPPERS) {
            _verify(mapper, new BigDecimal("0.25"), false);
            _verify(mapper, new BigDecimal("1E-100"), false);
        }
    }

    @Test
    public void overLimit() throws Exception
    {
        for (AvroMapper mapper : LIMITED_MAPPERS) {
            _verify(mapper, new BigDecimal("1E-101"), true);
        }
    }

    // Conversion from binary floating-point must not produce excessive scale
    @Test
    public void convertedWithinLimit() throws Exception
    {
        for (Number value : new Number[] { 0.1, 1.0e-20, 0.1f, 1.0e-30f }) {
            final AvroSchema schema = MAPPER.schemaFrom("""
                    {"type":"record","name":"D","fields":[{"name":"v","type":"%s"}]}
                    """.formatted((value instanceof Float) ? "float" : "double"));
            final byte[] doc = MAPPER.writer(schema).writeValueAsBytes(Map.of("v", value));
            for (AvroMapper mapper : LIMITED_MAPPERS) {
                try (JsonParser p = mapper.reader().with(schema).createParser(doc)) {
                    assertEquals(JsonToken.START_OBJECT, p.nextToken());
                    assertEquals(JsonToken.PROPERTY_NAME, p.nextToken());
                    assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                    assertEquals(new BigDecimal(value.toString()), p.getDecimalValue());
                }
            }
        }
    }

    // Integral values to be converted from original, not derived `double`
    @Test
    public void integralConvertedAfterDoubleAccess() throws Exception
    {
        final AvroSchema schema = MAPPER.schemaFrom("""
                {"type":"record","name":"D","fields":[{"name":"v","type":"long"}]}
                """);
        for (long value : new long[] { 255L, Long.MAX_VALUE }) {
            final byte[] doc = MAPPER.writer(schema).writeValueAsBytes(Map.of("v", value));
            try (JsonParser p = MAPPER.reader().with(schema).createParser(doc)) {
                assertEquals(JsonToken.START_OBJECT, p.nextToken());
                assertEquals(JsonToken.PROPERTY_NAME, p.nextToken());
                assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
                assertEquals((double) value, p.getDoubleValue());
                assertEquals(BigDecimal.valueOf(value), p.getDecimalValue());
            }
        }
    }

    private void _verify(AvroMapper mapper, BigDecimal value, boolean overLimit)
        throws Exception
    {
        for (String type : new String[] {
                "\"type\":\"bytes\"", "\"type\":\"fixed\",\"name\":\"F\",\"size\":48"
        }) {
            // Scale comes from schema, not content (and may not exceed precision)
            final AvroSchema schema = MAPPER.schemaFrom("""
                    {"type":"record","name":"D","fields":[
                      {"name":"v","type":{%s,"logicalType":"decimal","precision":%d,"scale":%d}}
                    ]}
                    """.formatted(type, value.scale(), value.scale()));
            final byte[] doc = MAPPER.writer(schema).writeValueAsBytes(Map.of("v", value));
            try (JsonParser p = mapper.reader().with(schema).createParser(doc)) {
                assertEquals(JsonToken.START_OBJECT, p.nextToken());
                assertEquals(JsonToken.PROPERTY_NAME, p.nextToken());
                assertEquals(JsonToken.VALUE_NUMBER_FLOAT, p.nextToken());
                if (overLimit) {
                    _verifyOverLimit(p, value);
                } else {
                    _verifyWithinLimit(p, value);
                }
                assertEquals(JsonToken.END_OBJECT, p.nextToken());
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
        verifyException(e, "BigDecimal scale (%d) magnitude exceeds the maximum allowed (%d"
                .formatted(value.scale(), MAX_SCALE));
    }
}
