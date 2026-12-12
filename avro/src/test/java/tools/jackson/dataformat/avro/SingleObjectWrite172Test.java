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
        byte[] expected = apacheMessages(original,
                new GenericData.Record(original.getAvroSchema()));
        assertArrayEquals(expected, singleObjectWriter(original.withReaderSchema(renamed))
                .writeValueAsBytes(Map.of()));
    }

    @Test
    public void encoderFlushRespectsTargetSettings() throws Exception {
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
            assertEquals(passFlush ? 2 : 0, out.flushes);
            assertEquals(0, out.closes);
        }
    }

    @Test
    public void flushUsesCurrentStreamFeature() throws Exception {
        AvroSchema schema = schema("'int'");
        ObjectWriter writer = singleObjectWriter(schema);
        for (ObjectWriter configured : List.of(writer,
                writer.without(AvroWriteFeature.AVRO_BUFFERING))) {
            Output out = new Output();
            try (AvroGenerator gen = (AvroGenerator) configured.createGenerator(out)) {
                gen.writeNumber(7);
                gen.configure(StreamWriteFeature.FLUSH_PASSED_TO_STREAM, false);
                gen.flush();
                assertArrayEquals(apacheMessages(schema, 7), out.toByteArray());
                assertEquals(0, out.flushes);
                gen.configure(StreamWriteFeature.FLUSH_PASSED_TO_STREAM, true);
                gen.flush();
                assertEquals(1, out.flushes);
            }
            assertEquals(1, out.closes);
        }
    }

    @Test
    public void closeDrainsScalarAfterFramedArray() throws Exception {
        AvroSchema union = schema("[{'type':'array','items':'int'},'int']");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(apacheMessages(union, List.of(1)));
        expected.write(new byte[] { 2, 14 });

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
    public void failedCloseDoesNotLeakPendingBytesToNextWriter() throws Exception {
        ObjectWriter writer = newMapper().writer(RECORD)
                .with(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AvroGenerator gen = (AvroGenerator) writer.createGenerator(out);
        gen.writeStartObject();
        gen.writeArrayPropertyStart("ids");
        gen.writeEndArray();
        gen.writeEndObject();
        gen.writeStartObject();
        gen.writeName("ids");
        assertThrows(StreamWriteException.class, gen::close);
        byte[] afterClose = out.toByteArray();

        byte[] next = writer.writeValueAsBytes(Map.of("ids", List.of(2)));
        assertArrayEquals(afterClose, out.toByteArray());
        GenericRecord expected = new GenericData.Record(RECORD.getAvroSchema());
        expected.put("ids", List.of(2));
        assertArrayEquals(apacheMessages(RECORD, expected), next);
    }

    @Test
    public void switchingToFileOutputDoesNotAppendAnUnwrittenValue() throws Exception {
        AvroSchema schema = schema("'null'");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AvroGenerator gen = (AvroGenerator) singleObjectWriter(schema).createGenerator(out)) {
            gen.writeNull();
            gen.disable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.enable(AvroWriteFeature.AVRO_FILE_OUTPUT);
        }
        assertArrayEquals(apacheMessages(schema, (Object) null), out.toByteArray());
    }

    @Test
    public void scalarAfterFormatSwitchUsesFileEncoding() throws Exception {
        AvroSchema schema = schema("'int'");
        byte[] first = apacheMessages(schema, 7);
        Output out = new Output();
        try (AvroGenerator gen = (AvroGenerator) singleObjectWriter(schema).createGenerator(out)) {
            gen.writeNumber(7);
            gen.disable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.enable(AvroWriteFeature.AVRO_FILE_OUTPUT);
            gen.writeNumber(8);
        }
        assertEquals(1, out.closes);
        assertEquals(8, readFileAfter(first, out.toByteArray()));
    }

    @Test
    public void pendingMessagePrecedesFileOutput() throws Exception {
        AvroSchema record = schema("{'type':'record','name':'Result',"
                + "'fields':[{'name':'id','type':'int'}]}");
        GenericRecord datum = new GenericData.Record(record.getAvroSchema());
        datum.put("id", 7);
        byte[] first = apacheMessages(record, datum);
        Output out = new Output();
        ObjectWriter writer = singleObjectWriter(record)
                .without(StreamWriteFeature.AUTO_CLOSE_TARGET);
        try (AvroGenerator gen = (AvroGenerator) writer.createGenerator(out)) {
            gen.writeStartObject();
            gen.writeNumberProperty("id", 7);
            gen.writeEndObject();
            gen.disable(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING);
            gen.enable(AvroWriteFeature.AVRO_FILE_OUTPUT);
            gen.writeStartObject();
            gen.writeNumberProperty("id", 8);
            gen.writeEndObject();
        }
        assertEquals(0, out.closes);
        GenericRecord result = (GenericRecord) readFileAfter(first, out.toByteArray());
        assertEquals(8, result.get("id"));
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

    private static Object readFileAfter(byte[] first, byte[] bytes) throws IOException {
        assertArrayEquals(first, Arrays.copyOf(bytes, first.length));
        try (DataFileStream<Object> file = new DataFileStream<>(
                new ByteArrayInputStream(bytes, first.length, bytes.length - first.length),
                new GenericDatumReader<>())) {
            Object value = file.next();
            assertFalse(file.hasNext());
            return value;
        }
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

    private static class Output extends ByteArrayOutputStream {
        int flushes;
        int closes;

        @Override
        public void flush() {
            ++flushes;
        }

        @Override
        public void close() {
            ++closes;
        }
    }
}
