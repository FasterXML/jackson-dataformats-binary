package com.fasterxml.jackson.dataformat.avro.schema;

import java.nio.ByteBuffer;

import org.apache.avro.Schema;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.dataformat.avro.AvroMapper;
import com.fasterxml.jackson.dataformat.avro.AvroSchema;
import com.fasterxml.jackson.dataformat.avro.AvroTestBase;

import static org.junit.jupiter.api.Assertions.assertEquals;

// `ByteBuffer` is written as binary, so its generated schema must be `bytes`
public class ByteBufferSchemaTest extends AvroTestBase
{
    public static class Payload {
        public ByteBuffer data;
    }

    private final AvroMapper MAPPER = newMapper();

    @Test
    public void byteBufferIsBytes() throws Exception
    {
        AvroSchema schema = MAPPER.schemaFor(Payload.class);
        Schema field = schema.getAvroSchema().getField("data").schema();
        if (field.getType() == Schema.Type.UNION) {
            field = field.getTypes().get(1);
        }
        assertEquals(Schema.Type.BYTES, field.getType());

        Payload input = new Payload();
        input.data = ByteBuffer.wrap(new byte[] { 1, -1, 0 });
        byte[] bytes = MAPPER.writer(schema).writeValueAsBytes(input);
        Payload result = MAPPER.readerFor(Payload.class).with(schema).readValue(bytes);
        assertEquals(input.data, result.data);
    }
}
