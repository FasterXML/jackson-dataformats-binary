package tools.jackson.dataformat.avro;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import tools.jackson.databind.DatabindContext;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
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
        // NOTE: not calling `super._typeFromId()`, to resolve and validate type id only
        //   once (type ids are resolved for every value), and to handle failures
        //   differently; but otherwise replicating what it does.
        if (_deniedUntypedIds.get(id) != null) {
            return null;
        }
        final JavaType t;
        try {
            t = ctxt.resolveAndValidateSubType(_baseType, id, _subTypeValidator);
        } catch (InvalidTypeIdException e) {
            // For "untyped" values, type ids validator does not allow (by default,
            //   ones for unregistered types not known to be safe, see
            //   `AvroSubTypeValidator`) are read as "natural" types; other failures
            //   ("Illegal subtype", PTV denial, not-a-subtype) propagate
            if (_baseType.isJavaLangObject()) {
                _deniedUntypedIds.put(id, Boolean.TRUE);
                return null;
            }
            throw e;
        }
        final DeserializationContext dctxt = (ctxt instanceof DeserializationContext dc)
                ? dc : null;
        if (t == null) {
            // [dataformats-binary#812]: Avro record names need not be Java class names
            //   (non-Java writer, changed namespace): let `DeserializationProblemHandler`s
            //   resolve these, but if none does, return `null` and let
            //   `AvroTypeDeserializer` decide (instead of failing, as
            //   `handleUnknownTypeId()` does by default)
            if (dctxt != null) {
                try {
                    return dctxt.handleUnknownTypeId(_baseType, id, this, "no such class found");
                } catch (InvalidTypeIdException e) {
                    return null;
                }
            }
            return null;
        }
        if ((dctxt != null) && !_allowedSubtypes.contains(id)
                && dctxt.isEnabled(DeserializationFeature.FAIL_ON_SUBTYPE_CLASS_NOT_REGISTERED)) {
            throw dctxt.invalidTypeIdException(_baseType, id,
"`DeserializationFeature.FAIL_ON_SUBTYPE_CLASS_NOT_REGISTERED` is enabled and the input class is not registered using `@JsonSubTypes` annotation");
        }
        return t;
    }
}
