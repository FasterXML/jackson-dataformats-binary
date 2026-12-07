package tools.jackson.dataformat.avro;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import tools.jackson.databind.DatabindContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.exc.InvalidTypeIdException;
import tools.jackson.databind.jsontype.NamedType;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;
import tools.jackson.databind.jsontype.impl.ClassNameIdResolver;
import tools.jackson.databind.util.SimpleLookupCache;

/**
 * {@link tools.jackson.databind.jsontype.TypeIdResolver} for Avro type IDs embedded in schemas.
 * Avro generally uses class names, but we want to also support named subtypes so that developers
 * can easily remap the embedded type IDs to a different runtime class.
 */
public class AvroTypeIdResolver extends ClassNameIdResolver
{
    private static final long serialVersionUID = 3L;

    /**
     * Maximum number of denied type ids to remember, see {@link #_deniedUntypedIds}.
     *
     * @since 3.4
     */
    private final static int MAX_DENIED_IDS = 200;

    private final Map<String, Class<?>> _idTypes;

    /**
     * Type ids for "untyped" values ({@link java.lang.Object}) that validator denied,
     * remembered to avoid creating an exception for every value with such id
     * (type ids are resolved for every value).
     *
     * @since 3.4
     */
    private final SimpleLookupCache<String, Boolean> _deniedUntypedIds
        = new SimpleLookupCache<>(16, MAX_DENIED_IDS);

    public AvroTypeIdResolver(JavaType baseType,
            PolymorphicTypeValidator stv, Collection<NamedType> subTypes) {
        // Registered subtypes are allowed by default validator even for "unsafe" base types
        super(baseType, subTypes, (stv instanceof AvroSubTypeValidator avroStv)
                ? avroStv.withRegisteredSubTypes(subTypes) : stv);
        _idTypes = new HashMap<>();
        if (subTypes != null) {
            for (NamedType namedType : subTypes) {
                _idTypes.put(namedType.getName(), namedType.getType());
            }
        }
    }

    @Override
    protected JavaType _typeFromId(DatabindContext ctxt, String id)
    {
        // primitive types don't have subclasses
        if (_baseType.isPrimitive()) {
            return _baseType;
        }
        // check if there's a specific type we should be using for this ID
        Class<?> subType = _idTypes.get(id);
        if (subType != null) {
            id = _idFrom(ctxt, null, subType);
        }
        // [dataformats-binary#812]: Avro record names need not be Java class names
        //   (non-Java writer, changed namespace); for those return `null` and let
        //   `AvroTypeDeserializer` decide: `super._typeFromId()` would instead call
        //   `handleUnknownTypeId()`, which throws. Other failures ("Illegal subtype",
        //   PTV denial, not-a-subtype) still propagate.
        if (_deniedUntypedIds.get(id) != null) {
            return null;
        }
        final JavaType t;
        try {
            t = ctxt.resolveAndValidateSubType(_baseType, id, _subTypeValidator);
        } catch (InvalidTypeIdException e) {
            // ... except that for "untyped" values, type ids validator does not allow
            //   (by default, ones for unregistered types not known to be safe, see
            //   `AvroSubTypeValidator`) are read as "natural" types as well
            if (_baseType.isJavaLangObject()) {
                _deniedUntypedIds.put(id, Boolean.TRUE);
                return null;
            }
            throw e;
        }
        if (t == null) {
            return null;
        }
        // Class exists: let `super` resolve it, with all its checks (like
        // `DeserializationFeature.FAIL_ON_SUBTYPE_CLASS_NOT_REGISTERED`)
        return super._typeFromId(ctxt, id);
    }
}
