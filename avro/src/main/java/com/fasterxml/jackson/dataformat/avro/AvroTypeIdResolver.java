package com.fasterxml.jackson.dataformat.avro;

import java.io.IOException;
import java.util.*;

import com.fasterxml.jackson.databind.DatabindContext;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.impl.ClassNameIdResolver;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.fasterxml.jackson.databind.util.LRUMap;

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
     * Maximum number of denied type ids to remember, see {@link #_deniedTypeIds}.
     *
     * @since 2.24
     */
    private final static int MAX_DENIED_IDS = 200;

    private final Map<String, Class<?>> _idTypes = new HashMap<>();

    /**
     * Type ids that validator denied, remembered to avoid creating an exception
     * for every value with such id (type ids are resolved for every value).
     *
     * @since 2.24
     */
    private final LRUMap<String, Boolean> _deniedTypeIds = new LRUMap<>(16, MAX_DENIED_IDS);

    // 04-Jan-2021, tatu: Not sure why this is being kept around, not used as of
    //    2.12; commenting out may be removed from 2.13
//    private final Map<Class<?>, String> _typeIds = new HashMap<>();

    public AvroTypeIdResolver(JavaType baseType, TypeFactory typeFactory,
            PolymorphicTypeValidator ptv,
            Collection<NamedType> subTypes)
    {
        // Registered subtypes are allowed by default validator even for "unsafe" base types
        super(baseType, typeFactory, subTypes, (ptv instanceof AvroSubTypeValidator)
                ? ((AvroSubTypeValidator) ptv).withRegisteredSubTypes(subTypes) : ptv);
        if (subTypes != null) {
            for (NamedType namedType : subTypes) {
                //registerSubtype(namedType.getType(), namedType.getName());
                _idTypes.put(namedType.getName(), namedType.getType());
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
        // check if there's a specific type we should be using for this ID
        Class<?> subType = _idTypes.get(id);
        if (subType != null) {
            id = _idFrom(null, subType, _typeFactory);
        }
        // NOTE: not calling `super._typeFromId()` since we need to know whether type id
        // was denied, and to avoid resolving it twice; but replicating what it does
        final DeserializationContext dctxt = (ctxt instanceof DeserializationContext)
                ? (DeserializationContext) ctxt : null;
        if ((dctxt != null) && !_allowedSubtypes.contains(id)
                && dctxt.isEnabled(DeserializationFeature.FAIL_ON_SUBTYPE_CLASS_NOT_REGISTERED)) {
            // AvroTypeDeserializer expects null if we can't map the type ID to a class
            return null;
        }
        if (_deniedTypeIds.get(id) != null) {
            return null;
        }
        final JavaType t;
        try {
            t = ctxt.resolveAndValidateSubType(_baseType, id, _subTypeValidator);
        } catch (InvalidTypeIdException e) {
            // Denied by validator (or class otherwise not usable): remember, to avoid
            // exception for every value. For "untyped" values these are read as "natural"
            // types (see `AvroSubTypeValidator`), for others handled as unknown type ids.
            // Type ids with no matching class (`null` below) are not remembered: that
            // may depend on context ClassLoader, see [dataformats-binary#908]
            _deniedTypeIds.put(id, Boolean.TRUE);
            return null;
        } catch (IllegalArgumentException e) {
            return null;
        }
        if ((t != null) || (dctxt == null)) {
            return t;
        }
        // No such class: let `DeserializationProblemHandler`s have a say
        try {
            return dctxt.handleUnknownTypeId(_baseType, id, this, "no such class found");
        } catch (InvalidTypeIdException | IllegalArgumentException e) {
            // AvroTypeDeserializer expects null if we can't map the type ID to a class; It will throw an appropriate error if we can't
            // find a usable type.
            return null;
        }
    }
}
