package tools.jackson.dataformat.protobuf;

import java.io.*;

import org.junit.jupiter.api.Test;

import tools.jackson.core.*;

import tools.jackson.databind.ObjectMapper;

import tools.jackson.dataformat.protobuf.schema.ProtobufSchema;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;

import static org.junit.jupiter.api.Assertions.*;

public class FactoryPropertiesTest extends ProtobufTestBase
{
    final ProtobufSchema POINT_SCHEMA;

    final ProtobufMapper MAPPER = ProtobufMapper.shared();

    private final ProtobufFactory PROTO_F = MAPPER.tokenStreamFactory();

    public FactoryPropertiesTest() throws IOException {
        POINT_SCHEMA = ProtobufSchemaLoader.std.parse(PROTOC_BOX, "Point");
    }

    @Test
    public void testProtoFactorySerializable() throws Exception
    {
        byte[] doc = _writeDoc(MAPPER);
        TokenStreamFactory f = MAPPER.tokenStreamFactory();
        assertNotNull(doc);

        // Ok: freeze dry factory, thaw, and try to use again:
        byte[] frozen = jdkSerialize(f);
        ProtobufFactory f2 = jdkDeserialize(frozen);
        assertNotNull(f2);
    }

    @Test
    public void testVersions() throws Exception
    {
        final Version expV = MAPPER.tokenStreamFactory().version();
        assertNotNull(expV);

        JsonGenerator g = MAPPER
                .writer()
                .with(POINT_SCHEMA)
                .createGenerator(new ByteArrayOutputStream());
        assertNotNull(g.version());
        assertEquals(expV, g.version());
        g.close();

        JsonParser p = MAPPER
                .reader()
                .with(POINT_SCHEMA)
                .createParser(_writeDoc(MAPPER));
        assertNotNull(p.version());
        assertEquals(expV, p.version());
        p.close();
    }

    @Test
    public void testCapabilities() throws Exception
    {
        assertTrue(PROTO_F.canHandleBinaryNatively());
        assertEquals(ProtobufReadFeature.class, PROTO_F.getFormatReadFeatureType());
        assertFalse(PROTO_F.isEnabled(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE));
        assertFalse(PROTO_F.isEnabled(ProtobufReadFeature.READ_ENUMS_AS_STRINGS));
        assertNull(PROTO_F.getFormatWriteFeatureType());
    }

    @Test
    public void testEnumNameReadFeature() throws Exception
    {
        ProtobufReadFeature feature = ProtobufReadFeature.READ_ENUMS_AS_STRINGS;
        assertFalse(feature.enabledByDefault());
        assertEquals(0, ProtobufReadFeature.collectDefaults());
        assertEquals(1, ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE.getMask());
        assertEquals(2, feature.getMask());

        ProtobufFactory factory = ProtobufFactory.builder().enable(feature).build();
        assertTrue(factory.isEnabled(feature));
        assertTrue(factory.copy().isEnabled(feature));
        assertTrue(factory.rebuild().build().isEnabled(feature));
        assertFalse(factory.rebuild().disable(feature).build().isEnabled(feature));

        ProtobufMapper mapper = ProtobufMapper.builder().configure(feature, true).build();
        assertTrue(mapper.isEnabled(feature));
        assertFalse(mapper.rebuild().disable(feature).build().isEnabled(feature));
        assertTrue(mapper.rebuild().disable(feature).enable(feature).build().isEnabled(feature));
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(EnumHandlingTest.PROTOC_STANDARD_ENUM);
        try (JsonParser p = mapper.reader().with(schema).createParser(new byte[] { 0x08, 0x01 })) {
            assertToken(JsonToken.START_OBJECT, p.nextToken());
            assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
            assertToken(JsonToken.VALUE_STRING, p.nextToken());
            assertEquals("SECOND", p.getString());
            assertToken(JsonToken.END_OBJECT, p.nextToken());
        }
    }

    @Test
    public void testInabilityToReadChars() throws Exception
    {
        final String EXP = "Cannot create parser for character-based";
        try {
            MAPPER.createParser("foo");
            fail();
        } catch (UnsupportedOperationException e) {
            verifyException(e, EXP);
        }
        try {
            MAPPER.createParser("foo".toCharArray());
            fail();
        } catch (UnsupportedOperationException e) {
            verifyException(e, EXP);
        }
        try {
            MAPPER.createParser(new StringReader("foo"));
            fail();
        } catch (UnsupportedOperationException e) {
            verifyException(e, EXP);
        }
    }

    @Test
    public void testInabilityToWriteChars() throws Exception
    {
        try {
            MAPPER.createGenerator(new StringWriter());
            fail();
        } catch (UnsupportedOperationException e) {
            verifyException(e, "Cannot create generator for character-based");
        }
    }

    @Test
    public void testStreamReadCapabilities() throws Exception
    {
        byte[] doc = _writeDoc(MAPPER);
        try (JsonParser p = MAPPER.createParser(doc)) {
            // 15-Jan-2021, tatu: 2.14 added this setting, not enabled in
            //    default set
            assertTrue(p.streamReadCapabilities().isEnabled(StreamReadCapability.EXACT_FLOATS));
        }
    }

    /*
    /**********************************************************************
    /* Helper methods
    /**********************************************************************
     */

    private byte[] _writeDoc(ObjectMapper m) throws IOException {
        return m.writerFor(Point.class)
                .with(POINT_SCHEMA)
                .writeValueAsBytes(new Point(1, 2));
    }

    private byte[] jdkSerialize(Object o) throws IOException
    {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1000);
        ObjectOutputStream obOut = new ObjectOutputStream(bytes);
        obOut.writeObject(o);
        obOut.close();
        return bytes.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private <T> T jdkDeserialize(byte[] raw) throws IOException
    {
        ObjectInputStream objIn = new ObjectInputStream(new ByteArrayInputStream(raw));
        try {
            return (T) objIn.readObject();
        } catch (ClassNotFoundException e) {
            fail("Missing class: "+e.getMessage());
            return null;
        } finally {
            objIn.close();
        }
    }
}
