package com.fasterxml.jackson.dataformat.avro;

import java.io.IOException;
import java.util.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DatabindContext;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.impl.ClassNameIdResolver;
import com.fasterxml.jackson.databind.type.TypeFactory;

/**
 * {@link com.fasterxml.jackson.databind.jsontype.TypeIdResolver} for Avro type IDs embedded in schemas. Avro generally uses class names,
 * but we want to also support named subtypes so that developers can easily remap the embedded type IDs to a different runtime class.
 *
 * @since 2.9
 */
public class AvroTypeIdResolver extends ClassNameIdResolver
{
    private static final long serialVersionUID = 1L;

    /**
     * Names of basic JDK types that may be bound to from "untyped" value even when not
     * registered as subtypes, see
     * {@link AvroParser.Feature#REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED}.
     */
    private final static Set<String> UNTYPED_SAFE_TYPES = new HashSet<>(Arrays.asList(
            "boolean", "byte", "char", "short", "int", "long", "float", "double",
            "Z", "B", "C", "S", "I", "J", "F", "D",
            Object.class.getName(), String.class.getName(),
            Boolean.class.getName(), Character.class.getName(),
            Byte.class.getName(), Short.class.getName(), Integer.class.getName(),
            Long.class.getName(), Float.class.getName(), Double.class.getName(),
            Number.class.getName(),
            java.math.BigInteger.class.getName(), java.math.BigDecimal.class.getName(),
            UUID.class.getName()));

    private final Map<String, Class<?>> _idTypes = new HashMap<>();

    /**
     * Names of classes of explicitly registered subtypes.
     */
    private final Set<String> _subTypeClassNames = new HashSet<>();

    // 04-Jan-2021, tatu: Not sure why this is being kept around, not used as of
    //    2.12; commenting out may be removed from 2.13
//    private final Map<Class<?>, String> _typeIds = new HashMap<>();

    public AvroTypeIdResolver(JavaType baseType, TypeFactory typeFactory,
            PolymorphicTypeValidator ptv,
            Collection<NamedType> subTypes)
    {
        super(baseType, typeFactory, subTypes, ptv);
        if (subTypes != null) {
            for (NamedType namedType : subTypes) {
                //registerSubtype(namedType.getType(), namedType.getName());
                _idTypes.put(namedType.getName(), namedType.getType());
                _subTypeClassNames.add(namedType.getType().getName());
            }
        }
    }

    /*// Not used as of Jackson 2.19
    @Override
    public void registerSubtype(Class<?> type, String name) {
        _idTypes.put(name, type);
//        _typeIds.put(type, name);
    }
    */

    @Override
    protected JavaType _typeFromId(String id, DatabindContext ctxt) throws IOException {
        // primitive types don't have subclasses
        if (_baseType.isPrimitive()) {
            return _baseType;
        }
        // For "untyped" values any class would do as subtype: so unless feature is
        // disabled, only use type ids of registered subtypes and basic JDK types
        if (_baseType.isJavaLangObject() && _requireRegisteredForUntyped(ctxt)
                && !_isAllowedForUntyped(id)) {
            return null;
        }
        // check if there's a specific type we should be using for this ID
        Class<?> subType = _idTypes.get(id);
        if (subType != null) {
            id = _idFrom(null, subType, _typeFactory);
        }
        try {
            return super._typeFromId(id, ctxt);
        } catch (InvalidTypeIdException | IllegalArgumentException e) {
            // AvroTypeDeserializer expects null if we can't map the type ID to a class; It will throw an appropriate error if we can't
            // find a usable type.
            return null;
        }
    }

    private static boolean _requireRegisteredForUntyped(DatabindContext ctxt) {
        if (ctxt instanceof DeserializationContext) {
            JsonParser p = ((DeserializationContext) ctxt).getParser();
            if (p instanceof AvroParser) {
                return ((AvroParser) p).isEnabled(AvroParser.Feature.REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED);
            }
        }
        return AvroParser.Feature.REQUIRE_REGISTERED_SUBTYPES_FOR_UNTYPED.enabledByDefault();
    }

    /**
     * Checks type id by name only, without loading classes named (except for
     * {@code java.util} ones): every class type id refers to -- including type
     * parameters and array element types -- has to be allowed.
     */
    private boolean _isAllowedForUntyped(String id) {
        if (_idTypes.containsKey(id)) {
            return true;
        }
        int start = 0;
        final int len = id.length();
        for (int i = 0; i <= len; ++i) {
            final char c = (i == len) ? ',' : id.charAt(i);
            if ((c == '<') || (c == '>') || (c == ',') || (c == ' ')) {
                if ((i > start) && !_isClassAllowedForUntyped(id.substring(start, i))) {
                    return false;
                }
                start = i + 1;
            }
        }
        return true;
    }

    private boolean _isClassAllowedForUntyped(String name) {
        // Arrays: either "[Lpackage.Name;" / "[I" or "package.Name[]"
        if (name.startsWith("[")) {
            int ix = name.lastIndexOf('[') + 1;
            if ((name.charAt(name.length() - 1) == ';') && (ix < name.length())
                    && (name.charAt(ix) == 'L')) {
                name = name.substring(ix + 1, name.length() - 1);
            } else {
                name = name.substring(ix);
            }
        }
        while (name.endsWith("[]")) {
            name = name.substring(0, name.length() - 2);
        }
        if (UNTYPED_SAFE_TYPES.contains(name) || _subTypeClassNames.contains(name)
                || _idTypes.containsKey(name)) {
            return true;
        }
        if (name.startsWith("java.util.")) {
            try {
                // JDK type, loaded without initializing
                Class<?> cls = Class.forName(name, false, null);
                return Collection.class.isAssignableFrom(cls)
                        || Map.class.isAssignableFrom(cls);
            } catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
        }
        return false;
    }
}
