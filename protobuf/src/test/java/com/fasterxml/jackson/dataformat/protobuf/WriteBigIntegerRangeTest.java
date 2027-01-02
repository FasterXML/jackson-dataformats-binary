package com.fasterxml.jackson.dataformat.protobuf;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.fasterxml.jackson.dataformat.protobuf.schema.ProtobufSchema;
import com.fasterxml.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// `BigInteger` values that do not fit in the field used to be silently truncated
public class WriteBigIntegerRangeTest extends ProtobufTestBase
{
    public static class BigIntegerBean {
        public BigInteger value;

        protected BigIntegerBean() { }
        public BigIntegerBean(BigInteger v) { value = v; }
    }

    private final ObjectMapper MAPPER = newObjectMapper();

    @Test
    public void longRangeRoundTrips() throws Exception
    {
        ProtobufSchema schema = schema("sint64");
        for (long v : new long[] { Long.MIN_VALUE, -1L, 0L, Long.MAX_VALUE }) {
            byte[] bytes = MAPPER.writer(schema).writeValueAsBytes(new BigIntegerBean(BigInteger.valueOf(v)));
            BigIntegerBean result = MAPPER.readerFor(BigIntegerBean.class).with(schema).readValue(bytes);
            assertEquals(BigInteger.valueOf(v), result.value);
        }
    }

    @Test
    public void unsignedRangeAllowed() throws Exception
    {
        ProtobufSchema schema = schema("uint64");
        BigInteger max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
        assertTrue(MAPPER.writer(schema).writeValueAsBytes(new BigIntegerBean(max)).length > 0);
    }

    @Test
    public void outOfRangeFails() throws Exception
    {
        BigInteger twoTo63 = BigInteger.ONE.shiftLeft(63);
        verifyFails("int64", BigInteger.ONE.shiftLeft(64));
        verifyFails("uint64", BigInteger.ONE.shiftLeft(64));
        verifyFails("int64", twoTo63.negate().subtract(BigInteger.ONE));
        verifyFails("sint64", twoTo63);
    }

    private void verifyFails(String type, BigInteger value) throws Exception
    {
        ProtobufSchema schema = schema(type);
        Exception e = assertThrows(Exception.class,
                () -> MAPPER.writer(schema).writeValueAsBytes(new BigIntegerBean(value)));
        verifyException(e, "out of range");
    }

    private ProtobufSchema schema(String type) throws Exception
    {
        return ProtobufSchemaLoader.std.parse(
                "message BigIntegerBean { optional " + type + " value = 1; }");
    }
}
