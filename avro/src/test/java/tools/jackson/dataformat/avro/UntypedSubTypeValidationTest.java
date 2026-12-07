package tools.jackson.dataformat.avro;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.DatabindContext;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.deser.DeserializationProblemHandler;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;
import tools.jackson.databind.jsontype.TypeIdResolver;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for limits {@link AvroSubTypeValidator} places, by default, on type ids from
 * schema for "untyped" values: schema must not be usable for instantiating (or
 * initializing) arbitrary classes. Except for enum types, which are known safe
 * (see {@code PolymorphicTypeValidator.isKnownSafeType()}): those do get initialized.
 */
public class UntypedSubTypeValidationTest extends AvroTestBase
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

    // Separate classes for cases where class does get initialized: only happens once
    public static class UnregisteredTrusted {
        static { initialized("UnregisteredTrusted"); }
        public String x;
    }

    public static class Registered {
        public String x;
    }

    public enum UnregisteredEnum {
        A, B;
    }

    public static class UnregisteredFromString {
        static { initialized("UnregisteredFromString"); }
        public UnregisteredFromString(String str) { }
    }

    static class UntypedWrapper {
        public Object f;
    }

    static final String NS = UntypedSubTypeValidationTest.class.getName();

    private static String record(String name) {
        return """
                {"type":"record","namespace":"%s","name":"%s",
                 "fields":[{"name":"x","type":"string"}]}
                """.formatted(NS, name);
    }

    private static String root(String fieldType) {
        return """
                {"type":"record","namespace":"test","name":"Root",
                 "fields":[{"name":"f","type":%s}]}
                """.formatted(fieldType);
    }

    private final AvroMapper MAPPER = newMapper();

    // Same encoding for all records: single String field
    private byte[] recordWithX(String value) throws Exception {
        return MAPPER.writer(MAPPER.schemaFrom(record("Any")))
                .writeValueAsBytes(Collections.singletonMap("x", value));
    }

    @Test
    public void unregisteredRecordReadAsMap() throws Exception
    {
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(record("Unregistered")))
                .readValue(recordWithX("value"));
        assertEquals(Collections.singletonMap("x", "value"), result);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    @Test
    public void unregisteredNestedRecordReadAsMap() throws Exception
    {
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(root("[\"null\"," + record("Unregistered") + "]")))
                // union index 1 (zigzag: 2), followed by the record
                .readValue(_concat(new byte[] { 2 }, recordWithX("value")));
        assertEquals(Collections.singletonMap("f", Collections.singletonMap("x", "value")),
                result);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    // Not just root values: also POJO properties with declared type of `Object`
    @Test
    public void unregisteredRecordAsUntypedPropertyReadAsMap() throws Exception
    {
        UntypedWrapper result = MAPPER.readerFor(UntypedWrapper.class)
                .with(MAPPER.schemaFrom(root(record("Unregistered"))))
                .readValue(recordWithX("value"));
        assertEquals(Collections.singletonMap("x", "value"), result.f);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    @Test
    public void unregisteredJavaClassPropertyReadAsString() throws Exception
    {
        final String schemaJson = root("""
                {"type":"string","java-class":"%s$UnregisteredFromString"}
                """.formatted(NS));
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(recordWithX("value"));
        assertEquals(Collections.singletonMap("f", "value"), result);
        assertFalse(INITIALIZED.contains("UnregisteredFromString"));
    }

    // Enum types are known to be safe (see `PolymorphicTypeValidator.isKnownSafeType()`)
    @Test
    public void enumTypeUsed() throws Exception
    {
        final String schemaJson = root("""
                {"type":"enum","namespace":"%s","name":"UnregisteredEnum","symbols":["A","B"]}
                """.formatted(NS));
        // enum index 1 (zigzag: 2)
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(new byte[] { 2 });
        assertEquals(Collections.singletonMap("f", UnregisteredEnum.B), result);
    }

    @Test
    public void knownSafeJdkTypeUsed() throws Exception
    {
        final UUID uuid = UUID.randomUUID();
        final String schemaJson = root("""
                {"type":"string","java-class":"java.util.UUID"}
                """);
        Object result = MAPPER.readerFor(Object.class)
                .with(MAPPER.schemaFrom(schemaJson))
                .readValue(recordWithX(uuid.toString()));
        assertEquals(Collections.singletonMap("f", uuid), result);
    }

    @Test
    public void registeredSubtypeUsed() throws Exception
    {
        AvroMapper mapper = mapperBuilder()
                .registerSubtypes(Registered.class)
                .build();
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Registered")))
                .readValue(recordWithX("value"));
        assertEquals(Registered.class, result.getClass());
        assertEquals("value", ((Registered) result).x);
    }

    // Registered subtypes also allowed as array element types, type parameters
    @Test
    public void registeredSubtypeAsElementTypeUsed() throws Exception
    {
        AvroMapper mapper = mapperBuilder()
                .registerSubtypes(Registered.class)
                .build();
        final String regName = Registered.class.getName();
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(_arraySchema("Registered", "[L"+regName+";")))
                .readValue(_arrayWithX("value"));
        assertEquals(Registered[].class, result.getClass());
        assertEquals("value", ((Registered[]) result)[0].x);

        result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(_arraySchema("Registered",
                        "java.util.ArrayList<"+regName+">")))
                .readValue(_arrayWithX("value"));
        assertEquals(ArrayList.class, result.getClass());
        assertEquals(Registered.class, ((List<?>) result).get(0).getClass());
    }

    @Test
    public void unregisteredElementTypeNotUsed() throws Exception
    {
        final String name = Unregistered.class.getName();
        for (String typeId : new String[] { "[L"+name+";", "java.util.ArrayList<"+name+">" }) {
            Object result = MAPPER.readerFor(Object.class)
                    .with(MAPPER.schemaFrom(_arraySchema("Unregistered", typeId)))
                    .readValue(_arrayWithX("value"));
            assertEquals(List.of(Collections.singletonMap("x", "value")), result,
                    "Wrong result for type id: "+typeId);
        }
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    private static String _arraySchema(String recordName, String typeId) {
        return """
                {"type":"array","items":%s,"java-class":"%s"}
                """.formatted(record(recordName), typeId);
    }

    private byte[] _arrayWithX(String value) throws Exception {
        return MAPPER.writer(MAPPER.schemaFrom("""
                {"type":"array","items":%s}
                """.formatted(record("Any"))))
                .writeValueAsBytes(List.of(Collections.singletonMap("x", value)));
    }

    // Declared (non-"untyped") types are not affected
    @Test
    public void typedReadNotAffected() throws Exception
    {
        Registered result = MAPPER.readerFor(Registered.class)
                .with(MAPPER.schemaFrom(record("Registered")))
                .readValue(recordWithX("value"));
        assertEquals("value", result.x);
    }

    // Custom validators can allow more types
    @Test
    public void customValidatorUsed() throws Exception
    {
        AvroMapper mapper = mapperBuilder()
                .polymorphicTypeValidator(BasicPolymorphicTypeValidator.builder()
                        .allowIfSubTypeIsKnownSafe()
                        .allowIfSubType(Registered.class)
                        .build())
                .build();
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Registered")))
                .readValue(recordWithX("value"));
        assertEquals(Registered.class, result.getClass());

        result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Unregistered")))
                .readValue(recordWithX("value"));
        assertEquals(Collections.singletonMap("x", "value"), result);
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    static class CountingValidator extends PolymorphicTypeValidator.Base {
        private static final long serialVersionUID = 1L;

        // Number of denials
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Validity validateSubType(DatabindContext ctxt, JavaType baseType,
                JavaType subType) {
            if (isKnownSafeType(subType)) {
                return Validity.ALLOWED;
            }
            calls.incrementAndGet();
            return Validity.DENIED;
        }
    }

    // Denied type ids are remembered: not validated (nor exception created) for every value
    @Test
    public void deniedTypeIdValidatedOnce() throws Exception
    {
        CountingValidator vld = new CountingValidator();
        AvroMapper mapper = mapperBuilder()
                .polymorphicTypeValidator(vld)
                .build();
        ObjectReader r = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Unregistered")));
        final byte[] doc = recordWithX("value");
        assertEquals(Collections.singletonMap("x", "value"), r.readValue(doc));
        final int denials = vld.calls.get();
        assertTrue(denials > 0);
        // No more denials (validation) for further values
        for (int i = 0; i < 5; ++i) {
            assertEquals(Collections.singletonMap("x", "value"), r.readValue(doc));
        }
        assertEquals(denials, vld.calls.get());
        assertFalse(INITIALIZED.contains("Unregistered"));
    }

    // `DeserializationProblemHandler` gets to resolve type ids with no matching class
    @Test
    public void problemHandlerUsedForUnknownTypeId() throws Exception
    {
        AvroMapper mapper = mapperBuilder()
                .addHandler(new DeserializationProblemHandler() {
                    @Override
                    public JavaType handleUnknownTypeId(DeserializationContext ctxt,
                            JavaType baseType, String subTypeId, TypeIdResolver idResolver,
                            String failureMsg) {
                        return "com.old.Moved".equals(subTypeId)
                                ? ctxt.constructType(Registered.class) : null;
                    }
                })
                .build();
        final String schemaJson = """
                {"type":"record","namespace":"com.old","name":"Moved",
                 "fields":[{"name":"x","type":"string"}]}
                """;
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(schemaJson))
                .readValue(recordWithX("value"));
        assertEquals(Registered.class, result.getClass());
        assertEquals("value", ((Registered) result).x);

        // and if handler does not resolve, still read as "natural" type
        result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("NoSuchClass")))
                .readValue(recordWithX("value"));
        assertEquals(Collections.singletonMap("x", "value"), result);
    }

    static class AllowAllCountingValidator extends PolymorphicTypeValidator.Base {
        private static final long serialVersionUID = 1L;

        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Validity validateSubType(DatabindContext ctxt, JavaType baseType,
                JavaType subType) {
            if (subType.hasRawClass(Registered.class)) {
                calls.incrementAndGet();
            }
            return Validity.ALLOWED;
        }
    }

    // Type ids are resolved and validated only once per value
    @Test
    public void typeIdValidatedOncePerValue() throws Exception
    {
        AllowAllCountingValidator vld = new AllowAllCountingValidator();
        AvroMapper mapper = mapperBuilder()
                .polymorphicTypeValidator(vld)
                .build();
        ObjectReader r = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("Registered")));
        final byte[] doc = recordWithX("value");
        assertEquals(Registered.class, r.readValue(doc).getClass());
        final int first = vld.calls.get();
        assertEquals(Registered.class, r.readValue(doc).getClass());
        assertEquals(1, vld.calls.get() - first);
    }

    // Behavior before 3.4 available, if schemas are trusted
    @Test
    public void trustedSchemasValidatorUsesAnyClass() throws Exception
    {
        AvroMapper mapper = mapperBuilder()
                .polymorphicTypeValidator(AvroSubTypeValidator.forTrustedSchemas())
                .build();
        Object result = mapper.readerFor(Object.class)
                .with(mapper.schemaFrom(record("UnregisteredTrusted")))
                .readValue(recordWithX("value"));
        assertEquals(UnregisteredTrusted.class, result.getClass());
        assertTrue(INITIALIZED.contains("UnregisteredTrusted"));
    }

    private static byte[] _concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }
}
