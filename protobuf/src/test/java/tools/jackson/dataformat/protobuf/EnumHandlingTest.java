package tools.jackson.dataformat.protobuf;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.type.TypeReference;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.cfg.EnumFeature;

import tools.jackson.dataformat.protobuf.schema.ProtobufSchema;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EnumHandlingTest extends ProtobufTestBase
{
    public enum TinyEnum {
        X;
    }

    public enum BigEnum {
        A, B, C, D, E,
        F, G, H, I, J;
    }

    // NOTE: deliberately has one more constant than `PROTOC_STANDARD_ENUM` declares:
    // `THIRD` shows that an id unknown to the schema (2) still binds by ordinal
    // (see `testUnknownStandardEnumRetainsExistingBehaviorByDefault`).
    // `@JsonEnumDefaultValue` on `SECOND`: for standard enums, databind's default is used
    // (`ProtobufReadFeature` does not apply); for `NonStandardEnum`, shows that the
    // fallback is the Protobuf default (first declared value), not the databind-level one.
    public enum StandardEnum {
        FIRST,
        @JsonEnumDefaultValue
        SECOND,
        THIRD;
    }

    public enum NonStandardEnum {
        FIRST,

        @JsonEnumDefaultValue
        SECOND;
    }

    public static class TinyEnumWrapper {
        public TinyEnum value;

        public TinyEnumWrapper() { }
        public TinyEnumWrapper(TinyEnum v) { value = v; }
    }

    public static class BigEnumWrapper {
        public BigEnum value;

        public BigEnumWrapper() { }
        public BigEnumWrapper(BigEnum v) { value = v; }
    }

    public static class StandardEnumWrapper {
        public StandardEnum value;
    }

    public static class NonStandardEnumWrapper {
        public NonStandardEnum value;
    }

    public static class EnumArrayWrapper {
        public NonStandardEnum[] value;
    }

    public static class EnumMapWrapper {
        public Map<String, NonStandardEnum> value;
    }

    public enum ReorderedEnum {
        SECOND, FIRST;
    }

    public static class ReorderedEnumWrapper {
        public ReorderedEnum value;
    }

    final protected static String PROTOC_STANDARD_ENUM =
            "message StandardEnumWrapper {\n"
            +" enum StandardEnum {\n"
            +"   FIRST = 0;\n"
            +"   SECOND = 1;\n"
            +" }\n"
            +" optional StandardEnum value = 1;\n"
            +"}\n"
    ;

    final protected static String PROTOC_NON_STANDARD_ENUM =
            "message NonStandardEnumWrapper {\n"
            +" enum NonStandardEnum {\n"
            +"   FIRST = 10;\n"
            +"   SECOND = 20;\n"
            +" }\n"
            +" optional NonStandardEnum value = 1;\n"
            +"}\n"
    ;

    /*
    /**********************************************************
    /* Test methods
    /**********************************************************
     */

    final ProtobufMapper MAPPER = newObjectMapper();

    @Test
    public void testBigEnum() throws Exception
    {
        ProtobufSchema schema = MAPPER.generateSchemaFor(BigEnumWrapper.class);
        final ObjectWriter w = MAPPER.writer(schema);
        BigEnumWrapper input = new BigEnumWrapper(BigEnum.H);

        byte[] bytes = w.writeValueAsBytes(input);

        assertNotNull(bytes);
        // type + short id == 2 bytes
        assertEquals(2, bytes.length);

        ObjectReader r =  MAPPER.readerFor(new TypeReference<BigEnumWrapper> () {}).with(schema);
        BigEnumWrapper result = r.readValue(bytes);
        assertEquals(input.value, result.value);
    }

    @Test
    public void testTinyEnum() throws Exception
    {
        ProtobufSchema schema = MAPPER.generateSchemaFor(TinyEnumWrapper.class);
        final ObjectWriter w = MAPPER.writer(schema);
        TinyEnumWrapper input = new TinyEnumWrapper(TinyEnum.X);

        byte[] bytes = w.writeValueAsBytes(input);

        assertNotNull(bytes);
        // type + short id == 2 bytes
        assertEquals(2, bytes.length);

        ObjectReader r =  MAPPER.readerFor(TinyEnumWrapper.class).with(schema);
        TinyEnumWrapper result = r.readValue(bytes);
        assertEquals(input.value, result.value);
    }

    @Test
    public void testUnknownNonStandardEnumFailsByDefault() throws Exception
    {
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(PROTOC_NON_STANDARD_ENUM);
        byte[] bytes = { 0x08, 0x01 };

        StreamReadException e = assertThrows(StreamReadException.class, () ->
                MAPPER.readerFor(NonStandardEnumWrapper.class)
                        .with(schema)
                        .readValue(bytes));
        verifyException(e, "Unknown id 1 (for enum field value)");
    }

    @Test
    public void testUnknownNonStandardEnumUsesProtobufDefault() throws Exception
    {
        ProtobufMapper mapper = ProtobufMapper.builder()
                .enable(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
                .build();
        assertTrue(mapper.isEnabled(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE));
        assertFalse(MAPPER.isEnabled(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE));
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(PROTOC_NON_STANDARD_ENUM);
        byte[] bytes = { 0x08, 0x1e };

        try (JsonParser p = mapper.reader().with(schema).createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(JsonToken.PROPERTY_NAME, p.nextToken());
            assertEquals("value", p.currentName());
            assertEquals(JsonToken.VALUE_STRING, p.nextToken());
            assertEquals("FIRST", p.getString());
            assertEquals(JsonToken.END_OBJECT, p.nextToken());
        }

        NonStandardEnumWrapper result = mapper.readerFor(NonStandardEnumWrapper.class)
                .with(schema)
                .readValue(bytes);
        assertEquals(NonStandardEnum.FIRST, result.value);
    }

    // Feature does not apply to standard enums: unknown id is exposed as-is, so that
    // databind-level unknown-enum handling still works
    @Test
    public void testUnknownStandardEnumLeftToDatabind() throws Exception
    {
        ProtobufMapper mapper = ProtobufMapper.builder()
                .enable(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
                .enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
                .build();
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(PROTOC_STANDARD_ENUM);
        byte[] bytes = { 0x08, 0x05 };

        try (JsonParser p = mapper.reader().with(schema).createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            assertEquals(JsonToken.PROPERTY_NAME, p.nextToken());
            assertEquals("value", p.currentName());
            assertEquals(JsonToken.VALUE_NUMBER_INT, p.nextToken());
            assertEquals(5, p.getIntValue());
            assertEquals(JsonToken.END_OBJECT, p.nextToken());
        }

        StandardEnumWrapper result = mapper.readerFor(StandardEnumWrapper.class)
                .with(schema)
                .readValue(bytes);
        assertEquals(StandardEnum.SECOND, result.value);
    }

    @Test
    public void testUnknownStandardEnumRetainsExistingBehaviorByDefault() throws Exception
    {
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(PROTOC_STANDARD_ENUM);
        byte[] bytes = { 0x08, 0x02 };

        StandardEnumWrapper result = MAPPER.readerFor(StandardEnumWrapper.class)
                .with(schema)
                .readValue(bytes);

        assertEquals(StandardEnum.THIRD, result.value);
    }

    @Test
    public void testEnumNames() throws Exception
    {
        for (boolean standard : new boolean[] { true, false }) {
            ProtobufSchema schema = ProtobufSchemaLoader.std.parse(standard
                    ? PROTOC_STANDARD_ENUM : PROTOC_NON_STANDARD_ENUM);
            for (boolean names : new boolean[] { false, true }) {
                ProtobufMapper mapper = names ? _enumNamesMapper() : MAPPER;
                for (NonStandardEnum value : NonStandardEnum.values()) {
                    NonStandardEnumWrapper input = new NonStandardEnumWrapper();
                    input.value = value;
                    int id = standard ? value.ordinal() : (value.ordinal() + 1) * 10;
                    byte[] bytes = { 0x08, (byte) id };
                    assertArrayEquals(bytes, mapper.writer(schema).writeValueAsBytes(input));
                    try (JsonParser p = mapper.reader().with(schema).createParser(bytes)) {
                        assertToken(JsonToken.START_OBJECT, p.nextToken());
                        assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
                        assertEquals("value", p.currentName());
                        _assertEnumValue(p, value.name(), id, names || !standard);
                        assertToken(JsonToken.END_OBJECT, p.nextToken());
                        assertNull(p.nextToken());
                    }
                    NonStandardEnumWrapper result = mapper.readerFor(NonStandardEnumWrapper.class)
                            .with(schema).readValue(bytes);
                    assertEquals(value, result.value);
                }
            }
        }
    }

    @Test
    public void testRepeatedEnumNames() throws Exception
    {
        for (boolean standard : new boolean[] { true, false }) {
            int first = standard ? 0 : 10;
            int second = standard ? 1 : 20;
            for (boolean packed : new boolean[] { false, true }) {
                ProtobufSchema schema = _enumSchema(standard,
                        "repeated E value = 1 [packed="+packed+"]; ");
                byte[] bytes = packed
                        ? new byte[] { 0x0a, 0x02, (byte) first, (byte) second }
                        : new byte[] { 0x08, (byte) first, 0x08, (byte) second };
                EnumArrayWrapper input = new EnumArrayWrapper();
                input.value = NonStandardEnum.values();
                for (boolean names : new boolean[] { false, true }) {
                    ProtobufMapper mapper = names ? _enumNamesMapper() : MAPPER;
                    // Reading names must not change writer output; decode fixed wire fixtures below.
                    assertArrayEquals(MAPPER.writer(schema).writeValueAsBytes(input),
                            mapper.writer(schema).writeValueAsBytes(input));
                    try (JsonParser p = mapper.reader().with(schema).createParser(bytes)) {
                        assertToken(JsonToken.START_OBJECT, p.nextToken());
                        assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
                        assertEquals("value", p.currentName());
                        assertToken(JsonToken.START_ARRAY, p.nextToken());
                        _assertEnumValue(p, "FIRST", first, names || !standard);
                        _assertEnumValue(p, "SECOND", second, names || !standard);
                        assertToken(JsonToken.END_ARRAY, p.nextToken());
                        assertToken(JsonToken.END_OBJECT, p.nextToken());
                        assertNull(p.nextToken());
                    }
                    EnumArrayWrapper result = mapper.readerFor(EnumArrayWrapper.class)
                            .with(schema).readValue(bytes);
                    assertArrayEquals(input.value, result.value);
                }
            }
        }
    }

    @Test
    public void testMapEnumNames() throws Exception
    {
        _testMapEnumNames(false);
    }

    @Test
    public void testAbsentMapEnumNames() throws Exception
    {
        _testMapEnumNames(true);
    }

    @Test
    public void testUnknownEnumIdsWithNames() throws Exception
    {
        for (boolean standard : new boolean[] { true, false }) {
            for (boolean names : new boolean[] { false, true }) {
                for (boolean fallback : new boolean[] { false, true }) {
                    ProtobufMapper mapper = (names ? _enumNamesMapper() : MAPPER).rebuild()
                            .configure(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE, fallback)
                            .enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
                            .build();
                    for (boolean map : new boolean[] { false, true }) {
                        ProtobufSchema schema = _enumSchema(standard, map
                                ? "map<string, E> value = 1;" : "optional E value = 1;");
                        byte[] bytes = map
                                ? new byte[] { 0x0a, 0x05, 0x0a, 0x01, 0x6b, 0x10, 0x05 }
                                : new byte[] { 0x08, 0x05 };
                        ObjectReader reader = mapper.readerFor(JsonNode.class).with(schema);
                        if (!standard && !fallback) {
                            StreamReadException e = assertThrows(StreamReadException.class,
                                    () -> reader.readValue(bytes));
                            verifyException(e, "Unknown id 5 (for enum field value)");
                        } else {
                            JsonNode value = reader.readTree(bytes).get("value");
                            if (map) {
                                value = value.get("k");
                            }
                            assertEquals(standard ? JsonToken.VALUE_NUMBER_INT : JsonToken.VALUE_STRING,
                                    value.asToken());
                            if (standard) {
                                assertEquals(5, value.asInt());
                            } else {
                                assertEquals("FIRST", value.asString());
                            }
                            if (map) {
                                EnumMapWrapper result = mapper.readerFor(EnumMapWrapper.class)
                                        .with(schema).readValue(bytes);
                                assertEquals(standard ? NonStandardEnum.SECOND : NonStandardEnum.FIRST,
                                        result.value.get("k"));
                            } else {
                                StandardEnumWrapper result = mapper.readerFor(StandardEnumWrapper.class)
                                        .with(schema).readValue(bytes);
                                assertEquals(standard ? StandardEnum.SECOND : StandardEnum.FIRST, result.value);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testEnumNamesUseSchemaInsteadOfJavaOrdinal() throws Exception
    {
        ProtobufSchema schema = ProtobufSchemaLoader.std.parse(PROTOC_STANDARD_ENUM);
        byte[] bytes = { 0x08, 0x01 };
        ReorderedEnumWrapper result = _enumNamesMapper().readerFor(ReorderedEnumWrapper.class)
                .with(schema).readValue(bytes);
        assertEquals(ReorderedEnum.SECOND, result.value);
        assertArrayEquals(bytes, MAPPER.writer(schema).writeValueAsBytes(result));
    }

    @Test
    public void testNextStringValueForFirstUnpackedEnum() throws Exception
    {
        _testNextStringValueForEnums(false, false);
    }

    @Test
    public void testNextStringValueForSubsequentUnpackedEnum() throws Exception
    {
        _testNextStringValueForEnums(false, true);
    }

    @Test
    public void testNextStringValueForPackedEnums() throws Exception
    {
        _testNextStringValueForEnums(true, false);
    }

    @Test
    public void testNextStringValueForNumericEnums() throws Exception
    {
        ProtobufMapper namesMapper = _enumNamesMapper().rebuild()
                .enable(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE).build();
        for (ProtobufMapper mapper : new ProtobufMapper[] { MAPPER, namesMapper }) {
            int first = (mapper == MAPPER) ? 0 : 5;
            for (byte[] bytes : new byte[][] {
                    { 0x08, (byte) first, 0x08, 0x05 },
                    { 0x0a, 0x02, (byte) first, 0x05 } }) {
                try (JsonParser p = _enumArrayParser(mapper, true, bytes)) {
                    _assertNextStringEnumValue(p, null, first);
                    _assertNextStringEnumValue(p, null, 5);
                    _assertEnumArrayEnd(p);
                }
            }
        }
    }

    @Test
    public void testNextStringValueForSparseEnums() throws Exception
    {
        try (JsonParser p = _enumArrayParser(MAPPER, false,
                new byte[] { 0x08, 0x0a, 0x08, 0x14 })) {
            _assertNextStringEnumValue(p, "FIRST", 10);
            _assertNextStringEnumValue(p, "SECOND", 20);
            _assertEnumArrayEnd(p);
        }
        byte[] unknown = { 0x0a, 0x02, 0x05, 0x14 };
        try (JsonParser p = _enumArrayParser(MAPPER, false, unknown)) {
            StreamReadException e = assertThrows(StreamReadException.class, () -> p.nextStringValue());
            verifyException(e, "Unknown id 5 (for enum field value)");
        }
        ProtobufMapper fallback = _enumNamesMapper().rebuild()
                .enable(ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE).build();
        try (JsonParser p = _enumArrayParser(fallback, false, unknown)) {
            _assertNextStringEnumValue(p, "FIRST", 10);
            _assertNextStringEnumValue(p, "SECOND", 20);
            _assertEnumArrayEnd(p);
        }
    }

    private void _testNextStringValueForEnums(boolean packed, boolean skipFirst) throws Exception
    {
        byte[] bytes = packed
                ? new byte[] { 0x0a, 0x02, 0x00, 0x01 }
                : new byte[] { 0x08, 0x00, 0x08, 0x01 };
        try (JsonParser p = _enumArrayParser(_enumNamesMapper(), true, bytes)) {
            if (skipFirst) {
                _assertEnumValue(p, "FIRST", 0, true);
            } else {
                _assertNextStringEnumValue(p, "FIRST", 0);
            }
            _assertNextStringEnumValue(p, "SECOND", 1);
            _assertEnumArrayEnd(p);
        }
    }

    private JsonParser _enumArrayParser(ProtobufMapper mapper, boolean standard, byte[] bytes) throws Exception {
        ProtobufSchema schema = _enumSchema(standard, "repeated E value = 1;");
        JsonParser p = mapper.reader().with(schema).createParser(bytes);
        assertToken(JsonToken.START_OBJECT, p.nextToken());
        assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
        assertEquals("value", p.currentName());
        assertToken(JsonToken.START_ARRAY, p.nextToken());
        return p;
    }

    private void _assertNextStringEnumValue(JsonParser p, String name, int id) throws Exception {
        String result = p.nextStringValue();
        if (name == null) {
            assertToken(JsonToken.VALUE_NUMBER_INT, p.currentToken());
            assertEquals(id, p.getIntValue());
        } else {
            assertToken(JsonToken.VALUE_STRING, p.currentToken());
            assertEquals(name, p.getString());
        }
        assertEquals(name, result);
    }

    private void _assertEnumArrayEnd(JsonParser p) throws Exception {
        assertNull(p.nextStringValue());
        assertToken(JsonToken.END_ARRAY, p.currentToken());
        assertNull(p.nextStringValue());
        assertToken(JsonToken.END_OBJECT, p.currentToken());
        assertNull(p.nextStringValue());
        assertNull(p.currentToken());
    }

    private void _testMapEnumNames(boolean absent) throws Exception
    {
        for (boolean standard : new boolean[] { true, false }) {
            ProtobufSchema schema = _enumSchema(standard, "map<string, E> value = 1;");
            for (boolean names : new boolean[] { false, true }) {
                ProtobufMapper mapper = names ? _enumNamesMapper() : MAPPER;
                int id = standard ? (absent ? 0 : 1) : (absent ? 10 : 20);
                String name = absent ? "FIRST" : "SECOND";
                byte[] bytes = absent
                        ? new byte[] { 0x0a, 0x03, 0x0a, 0x01, 0x6b }
                        : new byte[] { 0x0a, 0x05, 0x0a, 0x01, 0x6b, 0x10, (byte) id };
                try (JsonParser p = mapper.reader().with(schema).createParser(bytes)) {
                    assertToken(JsonToken.START_OBJECT, p.nextToken());
                    assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
                    assertEquals("value", p.currentName());
                    assertToken(JsonToken.START_OBJECT, p.nextToken());
                    assertToken(JsonToken.PROPERTY_NAME, p.nextToken());
                    assertEquals("k", p.currentName());
                    _assertEnumValue(p, name, id, names || !standard);
                    assertToken(JsonToken.END_OBJECT, p.nextToken());
                    assertToken(JsonToken.END_OBJECT, p.nextToken());
                    assertNull(p.nextToken());
                }
                EnumMapWrapper result = mapper.readerFor(EnumMapWrapper.class)
                        .with(schema).readValue(bytes);
                assertEquals(Map.of("k", NonStandardEnum.valueOf(name)), result.value);
                if (!absent) {
                    assertArrayEquals(bytes, mapper.writer(schema).writeValueAsBytes(result));
                }
            }
        }
    }

    private ProtobufMapper _enumNamesMapper() {
        return new ProtobufMapper(ProtobufFactory.builder()
                .enable(ProtobufReadFeature.READ_ENUMS_AS_STRINGS)
                .build());
    }

    private ProtobufSchema _enumSchema(boolean standard, String field) throws Exception {
        return ProtobufSchemaLoader.std.parse("enum E { FIRST = "+(standard ? 0 : 10)
                +"; SECOND = "+(standard ? 1 : 20)+"; }\n"
                +"message Wrapper { "+field+" }\n", "Wrapper");
    }

    private void _assertEnumValue(JsonParser p, String name, int id, boolean names) throws Exception {
        assertToken(names ? JsonToken.VALUE_STRING : JsonToken.VALUE_NUMBER_INT, p.nextToken());
        if (names) {
            assertEquals(name, p.getString());
        } else {
            assertEquals(id, p.getIntValue());
        }
    }
}
