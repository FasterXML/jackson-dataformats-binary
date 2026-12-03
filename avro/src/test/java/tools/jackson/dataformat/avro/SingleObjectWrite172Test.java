package tools.jackson.dataformat.avro;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.avro.Schema;
import org.apache.avro.file.DataFileStream;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.message.BinaryMessageDecoder;
import org.apache.avro.message.BinaryMessageEncoder;
import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SequenceWriter;
import tools.jackson.databind.SerializationFeature;

import static org.junit.jupiter.api.Assertions.*;

public class SingleObjectWrite172Test extends AvroTestBase
{
    private static final AvroSchema RECORD = schema("{'type':'record','name':'Batch',"
            + "'fields':[{'name':'ids','type':{'type':'array','items':'int'}}]}");

    @Test
    public void recordIsReadableByApacheAvro() throws Exception {
        List<Integer> ids = List.of(3, 5);
        byte[] bytes = singleObjectWriter(RECORD).writeValueAsBytes(Map.of("ids", ids));
        GenericRecord result = new BinaryMessageDecoder<GenericRecord>(
                GenericData.get(), RECORD.getAvroSchema()).decode(bytes);
        assertEquals(ids, result.get("ids"));

        GenericRecord expected = new GenericData.Record(RECORD.getAvroSchema());
        expected.put("ids", ids);
        assertArrayEquals(apacheMessages(RECORD, expected), bytes);
    }

    @Test
    public void mixedRootSequence() throws Exception {
        AvroSchema union = schema("['null','int','string',{'type':'array','items':'int'}]");
        List<Object> values = Arrays.asList(7, List.of(1, 2), "last", null);
        byte[] expected = apacheMessages(union, values.toArray());
        ObjectWriter writer = singleObjectWriter(union);
        for (ObjectWriter configured : List.of(writer,
                writer.without(AvroWriteFeature.AVRO_BUFFERING))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (SequenceWriter sequence = configured.writeValues(out)) {
                sequence.writeAll(values);
            }
            assertArrayEquals(expected, out.toByteArray());
        }
    }

    @Test
    public void zeroByteDatumsAndEmptySequence() throws Exception {
        AvroSchema schema = schema("'null'");
        ObjectWriter writer = singleObjectWriter(schema);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (SequenceWriter sequence = writer.writeValues(out)) {
            sequence.write(null);
            sequence.write(null);
        }
        assertArrayEquals(apacheMessages(schema, null, null), out.toByteArray());

        out.reset();
        writer.writeValues(out).close();
        assertEquals(0, out.size());
    }

    @Test
    public void headerUsesOriginalWriterSchema() throws Exception {
        AvroSchema original = schema("{'type':'record','name':'Before','fields':[]}");
        AvroSchema renamed = schema(
                "{'type':'record','name':'After','aliases':['Before'],'fields':[]}");
        byte[] expected = apacheMessages(original, new GenericData.Record(original.getAvroSchema()));
        assertArrayEquals(expected, singleObjectWriter(original.withReaderSchema(renamed))
                .writeValueAsBytes(Map.of()));
    }

    @Test
    public void encoderFlushRespectsTargetSettings() throws Exception {
        class Output extends ByteArrayOutputStream {
            int flushes;

            @Override
            public void flush() {
                ++flushes;
            }
        }
        AvroSchema schema = schema("'int'");
        byte[] message = apacheMessages(schema, 7);
        for (boolean passFlush : List.of(false, true)) {
            Output out = new Output();
            ObjectWriter writer = singleObjectWriter(schema)
                    .without(SerializationFeature.FLUSH_AFTER_WRITE_VALUE)
                    .without(StreamWriteFeature.AUTO_CLOSE_TARGET);
            writer = passFlush ? writer.with(StreamWriteFeature.FLUSH_PASSED_TO_STREAM)
                    : writer.without(StreamWriteFeature.FLUSH_PASSED_TO_STREAM);
            try (SequenceWriter sequence = writer.writeValues(out)) {
                sequence.write(7);
                assertEquals(0, out.size());
                assertEquals(0, out.flushes);
                sequence.flush();
                assertArrayEquals(message, out.toByteArray());
                assertEquals(passFlush ? 1 : 0, out.flushes);
            }
            if (!passFlush) {
                assertEquals(0, out.flushes);
            }
        }
    }

    @Test
    public void closeDrainsScalarAfterFramedArray() throws Exception {
        AvroSchema union = schema("[{'type':'array','items':'int'},'int']");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(apacheMessages(union, List.of(1)));
        expected.write(getMapper().writer(union).writeValueAsBytes(7));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AvroGenerator gen = (AvroGenerator) getMapper().writer(union).createGenerator(out)) {
            gen.enable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.writeStartArray();
            gen.writeNumber(1);
            gen.writeEndArray();
            gen.disable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.flush();
            assertArrayEquals(apacheMessages(union, List.of(1)), out.toByteArray());
            gen.writeNumber(7);
        }
        assertArrayEquals(expected.toByteArray(), out.toByteArray());
    }

    @Test
    public void writeFailurePreservesTargetOwnership() {
        class FailingOutput extends OutputStream {
            boolean closed;

            @Override
            public void write(int value) throws IOException {
                throw new IOException("write failed");
            }

            @Override
            public void close() throws IOException {
                closed = true;
                throw new IOException("close failed");
            }
        }
        for (boolean closeTarget : List.of(true, false)) {
            FailingOutput out = new FailingOutput();
            ObjectWriter writer = singleObjectWriter(schema("'int'"))
                    .without(SerializationFeature.FLUSH_AFTER_WRITE_VALUE);
            writer = closeTarget ? writer.with(StreamWriteFeature.AUTO_CLOSE_TARGET)
                    : writer.without(StreamWriteFeature.AUTO_CLOSE_TARGET);
            SequenceWriter sequence = writer.writeValues(out);
            sequence.write(7);
            JacksonException e = assertThrows(JacksonException.class, sequence::close);
            verifyException(e, "write failed");
            assertEquals(closeTarget, out.closed);
            if (closeTarget) {
                assertEquals("close failed", e.getCause().getSuppressed()[0].getMessage());
            }
        }
    }

    @Test
    public void pendingMessagePrecedesFileOutput() throws Exception {
        AvroSchema record = schema("{'type':'record','name':'Result',"
                + "'fields':[{'name':'id','type':'int'}]}");
        GenericRecord datum = new GenericData.Record(record.getAvroSchema());
        datum.put("id", 7);
        byte[] first = apacheMessages(record, datum);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AvroGenerator gen = (AvroGenerator) singleObjectWriter(record).createGenerator(out)) {
            gen.writeStartObject();
            gen.writeNumberProperty("id", 7);
            gen.writeEndObject();
            gen.disable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.enable(AvroWriteFeature.AVRO_FILE_OUTPUT);
            gen.writeStartObject();
            gen.writeNumberProperty("id", 8);
            gen.writeEndObject();
        }
        byte[] bytes = out.toByteArray();
        assertArrayEquals(first, Arrays.copyOf(bytes, first.length));
        try (DataFileStream<GenericRecord> file = new DataFileStream<>(
                new ByteArrayInputStream(bytes, first.length, bytes.length - first.length),
                new GenericDatumReader<>())) {
            assertEquals(8, file.next().get("id"));
            assertFalse(file.hasNext());
        }
    }

    @Test
    public void fileOutputConflictsBeforeWriting() {
        ObjectWriter writer = singleObjectWriter(RECORD).with(AvroWriteFeature.AVRO_FILE_OUTPUT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StreamWriteException e = assertThrows(StreamWriteException.class,
                () -> writer.writeValue(out, Map.of("ids", List.of(1))));
        verifyException(e, "AVRO_FILE_OUTPUT");
        assertEquals(0, out.size());
    }

    @Test
    public void rawOutputRemainsTheDefault() {
        AvroSchema schema = schema("'int'");
        assertArrayEquals(new byte[] { 14 }, getMapper().writer(schema).writeValueAsBytes(7));
    }

    private ObjectWriter singleObjectWriter(AvroSchema schema) {
        return getMapper().writer(schema).with(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
    }

    private static AvroSchema schema(String json) {
        return new AvroSchema(new Schema.Parser().parse(a2q(json)));
    }

    private static byte[] apacheMessages(AvroSchema schema, Object... values) throws Exception {
        BinaryMessageEncoder<Object> encoder = new BinaryMessageEncoder<>(GenericData.get(),
                schema.getAvroSchema());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object value : values) {
            encoder.encode(value, out);
        }
        return out.toByteArray();
    }
}
