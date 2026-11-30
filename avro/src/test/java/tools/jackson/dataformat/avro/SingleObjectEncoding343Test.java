package tools.jackson.dataformat.avro;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.avro.Schema;
import org.apache.avro.SchemaNormalization;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.generic.GenericRecordBuilder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.message.BinaryMessageEncoder;
import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MappingIterator;
import tools.jackson.databind.ObjectReader;
import tools.jackson.dataformat.avro.testsupport.ThrottledInputStream;

import static org.junit.jupiter.api.Assertions.*;

// [dataformats-binary#343]: reading Avro "Single Object Encoding"
public class SingleObjectEncoding343Test extends AvroTestBase
{
    private final static Schema SCHEMA = schema(
            "{'type':'record','name':'SampleRecord','fields':[{'name':'name','type':'string'}]}");

    private final static String INVALID_HEADER = "Invalid Avro Single Object Encoding header";

    private final AvroMapper[] MAPPERS = Arrays.stream(builders())
            .map(b -> new AvroMapper(b.build()))
            .toArray(AvroMapper[]::new);

    @Test
    public void testReadSingleObjectEncoding() throws Exception
    {
        // Single Object Encoding is what `SpecificRecord.toByteBuffer()` uses (Avro 1.8+)
        byte[] bytes = encodeSingleObject(SCHEMA, record("apm"));
        assertEquals((byte) 0xC3, bytes[0]);
        assertEquals((byte) 0x01, bytes[1]);

        for (AvroMapper mapper : MAPPERS) {
            ObjectReader r = singleObjectReader(mapper, SCHEMA);
            assertEquals("apm", r.readTree(bytes).get("name").asString());
            assertEquals("apm", r.readTree(new ByteArrayInputStream(bytes)).get("name").asString());
        }
    }

    @Test
    public void testReadSequenceOfSingleObjectValues() throws Exception
    {
        byte[] bytes = concat(encodeSingleObject(SCHEMA, record("a")),
                encodeSingleObject(SCHEMA, record("bc")));

        for (AvroMapper mapper : MAPPERS) {
            ObjectReader r = singleObjectReader(mapper, SCHEMA).forType(JsonNode.class);
            assertNames(r.readValues(bytes), "a", "bc");
            assertNames(r.readValues(new ThrottledInputStream(bytes, 3)), "a", "bc");
        }
    }

    @Test
    public void testReadWithReaderSchema() throws Exception
    {
        Schema readerSchema = schema("{'type':'record','name':'SampleRecord','fields':["
                + "{'name':'name','type':'string'},"
                + "{'name':'count','type':'int','default':7}]}");
        AvroSchema resolving = new AvroSchema(SCHEMA).withReaderSchema(new AvroSchema(readerSchema));
        byte[] bytes = encodeSingleObject(SCHEMA, record("apm"));

        for (AvroMapper mapper : MAPPERS) {
            JsonNode result = singleObjectReader(mapper, resolving).readTree(bytes);
            assertEquals("apm", result.get("name").asString());
            assertEquals(7, result.get("count").asInt());
        }
    }

    // Aliases of reader schema are applied to writer schema, but must not change
    // its fingerprint
    @Test
    public void testReadWithReaderSchemaAliases() throws Exception
    {
        Schema writerSchema = schema("{'type':'record','name':'OldRecord','fields':["
                + "{'name':'oldName','type':'string'}]}");
        AvroSchema reader = new AvroSchema(schema(
                "{'type':'record','name':'NewRecord','aliases':['OldRecord'],'fields':["
                + "{'name':'newName','type':'string','aliases':['oldName']}]}"));
        AvroSchema otherReader = new AvroSchema(schema(
                "{'type':'record','name':'NewRecord','aliases':['OldRecord'],'fields':["
                + "{'name':'newName','type':'string','aliases':['oldName']},"
                + "{'name':'count','type':'int','default':7}]}"));
        GenericRecord record = new GenericData.Record(writerSchema);
        record.put("oldName", "apm");
        byte[] bytes = encodeSingleObject(writerSchema, record);

        AvroSchema writer = new AvroSchema(writerSchema);
        AvroSchema[] schemas = new AvroSchema[] {
                writer.withReaderSchema(reader),
                writer.withUnsafeReaderSchema(reader),
                writer.withReaderSchema(reader).withReaderSchema(otherReader),
                writer.withReaderSchema(reader).withUnsafeReaderSchema(otherReader)
        };
        for (AvroSchema schema : schemas) {
            assertEquals(writer.getWriterFingerprint(), schema.getWriterFingerprint());
        }
        // Writer schema that equals the aliased one has a different fingerprint,
        // and so the resolving schemas must not be equal either
        AvroSchema renamed = new AvroSchema(schema("{'type':'record','name':'NewRecord','fields':["
                + "{'name':'newName','type':'string'}]}")).withReaderSchema(otherReader);
        assertNotEquals(writer.getWriterFingerprint(), renamed.getWriterFingerprint());
        assertNotEquals(writer.withReaderSchema(otherReader), renamed);

        for (AvroMapper mapper : MAPPERS) {
            for (AvroSchema schema : schemas) {
                assertEquals("apm", singleObjectReader(mapper, schema).readTree(bytes)
                        .get("newName").asString());
            }
            assertEquals(7, singleObjectReader(mapper, schemas[2]).readTree(bytes)
                    .get("count").asInt());
        }
    }

    // 0-field records consume no content, but their headers do
    @Test
    public void testReadEmptyRecords() throws Exception
    {
        Schema emptySchema = schema("{'type':'record','name':'Empty','fields':[]}");
        byte[] value = encodeSingleObject(emptySchema, new GenericData.Record(emptySchema));
        byte[] bytes = concat(value, value);
        assertEquals(20, bytes.length);

        for (AvroMapper mapper : MAPPERS) {
            try (MappingIterator<JsonNode> it = singleObjectReader(mapper, emptySchema)
                    .forType(JsonNode.class).readValues(bytes)) {
                assertEquals(0, it.nextValue().size());
                assertEquals(0, it.nextValue().size());
                assertFalse(it.hasNextValue());
            }
        }
    }

    @Test
    public void testFailForTruncatedHeader() throws Exception
    {
        byte[] bytes = Arrays.copyOf(encodeSingleObject(SCHEMA, record("apm")), 6);

        for (AvroMapper mapper : MAPPERS) {
            JacksonException e = assertThrows(JacksonException.class,
                    () -> singleObjectReader(mapper, SCHEMA).readTree(bytes));
            // Apache decoder reports end-of-input as `EOFException`, wrapped
            if (!(e.getCause() instanceof EOFException)) {
                verifyException(e, "end-of-input");
            }
        }
    }

    @Test
    public void testFailForMissingHeader() throws Exception
    {
        byte[] otherVersion = encodeSingleObject(SCHEMA, record("apm"));
        otherVersion[1] = 0x02;
        byte[] otherMarker = encodeSingleObject(SCHEMA, record("apm"));
        otherMarker[0] = (byte) 0xC2;
        byte[] noHeader = encodeBinary(record("no header in this one"));

        for (AvroMapper mapper : MAPPERS) {
            ObjectReader r = singleObjectReader(mapper, SCHEMA);
            verifyException(assertThrows(StreamReadException.class, () -> r.readTree(noHeader)),
                    INVALID_HEADER);
            verifyException(assertThrows(StreamReadException.class, () -> r.readTree(otherVersion)),
                    INVALID_HEADER + ": expected marker bytes 0xC3 0x01, got 0xC3 0x02");
            verifyException(assertThrows(StreamReadException.class, () -> r.readTree(otherMarker)),
                    INVALID_HEADER + ": expected marker bytes 0xC3 0x01, got 0xC2 0x01");
        }
    }

    @Test
    public void testFailForFingerprintMismatch() throws Exception
    {
        Schema otherSchema = schema(
                "{'type':'record','name':'OtherRecord','fields':[{'name':'name','type':'string'}]}");
        byte[] bytes = encodeSingleObject(otherSchema, record("apm"));
        String fingerprints = String.format(
                "value has 0x%016X, writer schema used for reading has 0x%016X",
                SchemaNormalization.parsingFingerprint64(otherSchema),
                SchemaNormalization.parsingFingerprint64(SCHEMA));

        for (AvroMapper mapper : MAPPERS) {
            StreamReadException e = assertThrows(StreamReadException.class,
                    () -> singleObjectReader(mapper, SCHEMA).readTree(bytes));
            verifyException(e, "schema fingerprint mismatch");
            verifyException(e, fingerprints);
        }
    }

    @Test
    public void testFailForValueWithoutHeaderInSequence() throws Exception
    {
        byte[] bytes = concat(encodeSingleObject(SCHEMA, record("a")),
                encodeBinary(record("no header in this one")));

        for (AvroMapper mapper : MAPPERS) {
            try (MappingIterator<JsonNode> it = singleObjectReader(mapper, SCHEMA)
                    .forType(JsonNode.class).readValues(bytes)) {
                assertEquals("a", it.nextValue().get("name").asString());
                verifyException(assertThrows(StreamReadException.class, it::nextValue),
                        INVALID_HEADER);
            }
        }
    }

    @Test
    public void testHeadersCountForMaxDocumentLength() throws Exception
    {
        byte[] value = encodeSingleObject(SCHEMA, record("abc"));
        byte[] bytes = concat(value, value, value);
        assertEquals(42, bytes.length);

        for (int maxLength : new int[] { 41, 42 }) {
            StreamReadConstraints constraints = StreamReadConstraints.builder()
                    .maxDocumentLength(maxLength).build();
            for (AvroFactoryBuilder b : builders()) {
                AvroMapper mapper = new AvroMapper(b.streamReadConstraints(constraints).build());
                try (MappingIterator<JsonNode> it = singleObjectReader(mapper, SCHEMA)
                        .forType(JsonNode.class).readValues(new ByteArrayInputStream(bytes))) {
                    if (maxLength < bytes.length) {
                        assertThrows(StreamConstraintsException.class, it::readAll);
                    } else {
                        assertEquals(3, it.readAll().size());
                    }
                }
            }
        }
    }

    // Fingerprint must be calculated the same way as by Apache Avro lib, for
    // schema using all kinds of attributes that are not part of Parsing Canonical Form
    @Test
    public void testWriterFingerprintSameAsApache() throws Exception
    {
        Schema schema = schema("{"
                +"'type':'record','name':'Order','namespace':'com.example.orders',"
                +"'doc':'An order','aliases':['OldOrder'],'custom':'value',"
                +"'fields':["
                +" {'name':'id','type':{'type':'string','logicalType':'uuid'},"
                +"  'default':'00000000-0000-0000-0000-000000000000','doc':'Id','aliases':['key']},"
                +" {'name':'created','type':{'type':'long','logicalType':'timestamp-millis'},'default':0},"
                +" {'name':'amount','type':{'type':'bytes','logicalType':'decimal','precision':9,'scale':2},"
                +"  'default':''},"
                +" {'name':'status','type':{'type':'enum','name':'Status','namespace':'com.example.common',"
                +"  'symbols':['NEW','DONE'],'default':'NEW'},'default':'DONE','order':'descending'},"
                +" {'name':'code','type':{'type':'fixed','name':'Code','size':2},'default':'ab'},"
                +" {'name':'tags','type':{'type':'map',"
                +"  'values':{'type':'array','items':'com.example.common.Status'}},'default':{}},"
                +" {'name':'next','type':['null','Order'],'default':null},"
                +" {'name':'line','type':{'type':'record','name':'Line',"
                +"  'fields':[{'name':'qty','type':'int','default':1}]},'default':{'qty':2}}"
                +"]}");
        byte[] bytes = encodeSingleObject(schema, new GenericRecordBuilder(schema).build());
        long fingerprint = ByteBuffer.wrap(bytes, 2, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        assertEquals(fingerprint, new AvroSchema(schema).getWriterFingerprint());

        for (AvroMapper mapper : MAPPERS) {
            JsonNode result = singleObjectReader(mapper, schema).readTree(bytes);
            assertEquals("DONE", result.get("status").asString());
            assertEquals(2, result.get("line").get("qty").asInt());
        }
    }

    @Test
    public void testReadNonRecordRoots() throws Exception
    {
        final Object[][] cases = new Object[][] {
            { "'string'", "abc", "\"abc\"" },
            { "'long'", 123L, "123" },
            { "'null'", null, "null" },
            { "['null','string']", "x", "\"x\"" },
            { "{'type':'array','items':'int'}", List.of(1, 2), "[1,2]" },
            { "{'type':'map','values':'int'}", Map.of("k", 3), "{\"k\":3}" },
            { "{'type':'enum','name':'Size','symbols':['S','M']}",
                new GenericData.EnumSymbol(null, "M"), "\"M\"" },
            { "{'type':'fixed','name':'Pair','size':2}",
                new GenericData.Fixed(null, new byte[] { 1, 2 }), "\"AQI=\"" }
        };
        for (Object[] c : cases) {
            final Schema schema = schema((String) c[0]);
            final byte[] value = encodeSingleObject(schema, c[1]);
            final byte[] bytes = concat(value, value);

            for (AvroMapper mapper : MAPPERS) {
                ObjectReader r = singleObjectReader(mapper, schema)
                        .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                for (boolean stream : new boolean[] { false, true }) {
                    try (JsonParser p = stream
                            ? r.createParser(new ThrottledInputStream(bytes, 3))
                            : r.createParser(bytes)) {
                        assertEquals(c[2], r.readTree(p).toString());
                        assertEquals(c[2], r.readTree(p).toString());
                        assertNull(p.nextToken());
                    }
                }
            }
        }
    }

    @Test
    public void testHeaderNotExposedAsBinaryValue() throws Exception
    {
        byte[] bytes = encodeSingleObject(SCHEMA, record("apm"));
        Schema stringSchema = Schema.create(Schema.Type.STRING);
        byte[] base64 = encodeSingleObject(stringSchema, "AQI=");

        for (AvroMapper mapper : MAPPERS) {
            try (JsonParser p = singleObjectReader(mapper, SCHEMA).createParser(bytes)) {
                assertToken(JsonToken.START_OBJECT, p.nextToken());
                assertNull(p.getEmbeddedObject());
            }
            byte[] value = singleObjectReader(mapper, stringSchema)
                    .forType(byte[].class)
                    .readValue(base64);
            assertArrayEquals(new byte[] { 1, 2 }, value);
        }
    }

    // Contrast: regular Avro binary encoding (NOT Single Object Encoding) works as before
    @Test
    public void testReadRegularBinaryEncoding() throws Exception
    {
        byte[] bytes = encodeBinary(record("apm"));
        // First byte is length of String (3 as zigzag VarInt), not 0xC3
        assertEquals((byte) 0x06, bytes[0]);

        for (AvroMapper mapper : MAPPERS) {
            JsonNode result = mapper.reader(new AvroSchema(SCHEMA)).readTree(bytes);
            assertEquals("apm", result.get("name").asString());
        }
    }

    /*
    /**********************************************************************
    /* Helper methods
    /**********************************************************************
     */

    private static AvroFactoryBuilder[] builders() {
        return new AvroFactoryBuilder[] {
                AvroFactory.builderWithNativeDecoder(),
                AvroFactory.builderWithApacheDecoder(),
                AvroFactory.builderWithApacheDecoder().disable(AvroReadFeature.AVRO_BUFFERING)
        };
    }

    private static ObjectReader singleObjectReader(AvroMapper mapper, Schema schema) {
        return singleObjectReader(mapper, new AvroSchema(schema));
    }

    private static ObjectReader singleObjectReader(AvroMapper mapper, AvroSchema schema) {
        return mapper.reader(schema)
                .with(AvroReadFeature.READ_SINGLE_OBJECT_ENCODING);
    }

    private static void assertNames(MappingIterator<JsonNode> it, String... names) throws Exception
    {
        try (it) {
            List<JsonNode> values = it.readAll();
            assertEquals(names.length, values.size());
            for (int i = 0; i < names.length; ++i) {
                assertEquals(names[i], values.get(i).get("name").asString());
            }
        }
    }

    private static Schema schema(String json) {
        return new Schema.Parser().parse(a2q(json));
    }

    private static GenericRecord record(String name) {
        GenericRecord record = new GenericData.Record(SCHEMA);
        record.put("name", name);
        return record;
    }

    private static byte[] encodeSingleObject(Schema schema, Object datum) throws Exception
    {
        ByteBuffer buf = new BinaryMessageEncoder<Object>(GenericData.get(), schema).encode(datum);
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }

    private static byte[] encodeBinary(GenericRecord record) throws Exception
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new GenericDatumWriter<GenericRecord>(record.getSchema()).write(record, encoder);
        encoder.flush();
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) throws Exception
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part);
        }
        return out.toByteArray();
    }
}
