package com.fasterxml.jackson.dataformat.protobuf.schemagen;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.SerializationFeature;

import com.fasterxml.jackson.dataformat.protobuf.ProtobufMapper;
import com.fasterxml.jackson.dataformat.protobuf.ProtobufTestBase;
import com.fasterxml.jackson.dataformat.protobuf.schema.ProtobufSchema;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

// The generated schema has to match how `char[]` is written
public class CharArraySchemaTest extends ProtobufTestBase
{
    public static class Secret {
        public char[] value;
    }

    @Test
    public void charArrayAsString() throws Exception
    {
        ProtobufMapper mapper = newObjectMapper();
        ProtobufSchema schema = mapper.generateSchemaFor(Secret.class);
        verifyRoundTrips(mapper, schema, "", "a", "abc");
    }

    @Test
    public void charArrayAsArray() throws Exception
    {
        ProtobufMapper mapper = newObjectMapper();
        mapper.enable(SerializationFeature.WRITE_CHAR_ARRAYS_AS_JSON_ARRAYS);
        ProtobufSchema schema = mapper.generateSchemaFor(Secret.class);
        // (an empty repeated field is not written at all, so no "" here)
        verifyRoundTrips(mapper, schema, "a", "abc");
    }

    private void verifyRoundTrips(ProtobufMapper mapper, ProtobufSchema schema,
            String... texts) throws Exception
    {
        for (String text : texts) {
            Secret input = new Secret();
            input.value = text.toCharArray();
            Secret result = mapper.readerFor(Secret.class).with(schema)
                    .readValue(mapper.writer(schema).writeValueAsBytes(input));
            assertArrayEquals(input.value, result.value);
        }
    }
}
