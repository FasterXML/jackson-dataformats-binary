package com.fasterxml.jackson.dataformat.avro;

import java.util.*;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link AvroParser.Feature#REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED}: type ids
 * from schema must not be used for instantiating (or initializing) arbitrary classes
 * when binding "untyped" values.
 */
public class UntypedRegisteredSubtypesTest extends AvroTestBase
{
    // Names of classes initialized: kept here since accessing a static member of
    // class itself would trigger initialization
    static final List<String> INITIALIZED = Collections.synchronizedList(new ArrayList<>());

    static void initialized(String name) {
        INITIALIZED.add(name);
    }

    public static class Unregistered {
        static { initialized("Unregistered"); }
        public String x;
    }

    // Separate class for "feature disabled" case: classes only get initialized once
    public static class UnregisteredLegacy {
        static { initialized("UnregisteredLegacy"); }
        public String x;
    }

    public static class Registered {
        public String x;
    }

    public enum UnregisteredEnum {
        A, B;
        static { initialized("UnregisteredEnum"); }
    }

    public static class UnregisteredFromString {
        static { initialized("UnregisteredFromString"); }
        public UnregisteredFromString(String str) { }
    }

    static final String NS = UntypedRegisteredSubtypesTest.class.getName();

    private static String record(String name) {
        return "{\"type\":\"record\",\"namespace\":\"" + NS + "\",\"name\":\"" + name
                + "\",\"fields\":[{\"name\":\"x\",\"type\":\"string\"}]}";
    }

    private static String root(String fieldType) {
        return "{\"type\":\"record\",\"namespace\":\"test\",\"name\":\"Root\",\"fields\":["
                + "{\"name\":\"f\",\"type\":" + fieldType + "}]}";
    }

    private final AvroMapper MAPPER = newMapper();

    private final AvroMapper LEGACY_MAPPER = AvroMapper.builder()
            .disable(AvroParser.Feature.REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED)
            .build();

    // Same encoding for all records: single String field
    private byte[] recordWithX() throws Exception {
        return MAPPER.writer(MAPPER.schemaFrom(record("Any")))
                .writeValueAsBytes(Collections.singletonMap("x", "value"));
    }

    @Test
    public void testFeatureEnabledByDefault() {
        assertTrue(AvroParser.Feature.REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED.enabledByDefault());
        assertTrue(new AvroFactory().isEnabled(AvroParser.Feature.REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED));
    }

    @Test
    public void testUnregisteredRecordReadAsMap() throws Exception
    {
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(record("Unregistered")))
                .readValue(recordWithX());
        assertEquals(Collections.singletonMap("x", "value"), result);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    @Test
    public void testUnregisteredNestedRecordReadAsMap() throws Exception
    {
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(root("[\"null\"," + record("Unregistered") + "]")))
                // union index 1 (zigzag: 2), followed by the record
                .readValue(_concat(new byte[] { 2 }, recordWithX()));
        assertEquals(Collections.singletonMap("f", Collections.singletonMap("x", "value")), result);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    @Test
    public void testUnregisteredEnumReadAsString() throws Exception
    {
        final String schemaJson = root("{\"type\":\"enum\",\"namespace\":\"" + NS
                + "\",\"name\":\"UnregisteredEnum\",\"symbols\":[\"A\",\"B\"]}");
        // enum index 1 (zigzag: 2)
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(new byte[] { 2 });
        assertEquals(Collections.singletonMap("f", "B"), result);
        assertFalse(INITIALIZED.contains("UnregisteredEnum"));
    }

    @Test
    public void testUnregisteredJavaClassPropertyReadAsString() throws Exception
    {
        final String schemaJson = root("{\"type\":\"string\",\"java-class\":\"" + NS
                + "$UnregisteredFromString\"}");
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(recordWithX());
        assertEquals(Collections.singletonMap("f", "value"), result);
        assertFalse(INITIALIZED.contains("UnregisteredFromString"));
    }

    @Test
    public void testBasicJdkTypeStillUsed() throws Exception
    {
        final UUID uuid = UUID.randomUUID();
        final String schemaJson = root("{\"type\":\"string\",\"java-class\":\"java.util.UUID\"}");
        byte[] avro = MAPPER.writer(MAPPER.schemaFrom(record("Any")))
                .writeValueAsBytes(Collections.singletonMap("x", uuid.toString()));
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(avro);
        assertEquals(Collections.singletonMap("f", uuid), result);
    }

    @Test
    public void testRegisteredSubtypeStillUsed() throws Exception
    {
        AvroMapper mapper = newMapper();
        mapper.registerSubtypes(Registered.class);
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Registered")))
                .readValue(recordWithX());
        assertEquals(Registered.class, result.getClass());
        assertEquals("value", ((Registered) result).x);
    }

    // Declared (non-"untyped") types are not affected
    @Test
    public void testTypedReadNotAffected() throws Exception
    {
        Registered result = MAPPER.readerFor(Registered.class)
                .with(MAPPER.schemaFrom(record("Registered")))
                .readValue(recordWithX());
        assertEquals("value", result.x);
    }

    @Test
    public void testFeatureDisabledUsesAnyClass() throws Exception
    {
        Object result = LEGACY_MAPPER.readerFor(Object.class)
                .with(LEGACY_MAPPER.schemaFrom(record("UnregisteredLegacy")))
                .readValue(recordWithX());
        assertEquals(UnregisteredLegacy.class, result.getClass());
        assertTrue(INITIALIZED.contains("UnregisteredLegacy"));
    }

    private static byte[] _concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }
}
