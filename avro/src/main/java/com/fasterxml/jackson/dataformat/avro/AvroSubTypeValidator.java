package com.fasterxml.jackson.dataformat.avro;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.cfg.MapperConfig;
import com.fasterxml.jackson.databind.jsontype.DefaultBaseTypeLimitingValidator;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;

/**
 * {@link PolymorphicTypeValidator} implementation used by default with Avro's
 * polymorphic type handling, where type ids come from Avro schema (names of
 * record, enum and fixed types; {@code java-class} and related properties).
 *<p>
 * For most base types all subtypes are allowed, since the declared base type
 * (along with {@code @Union} annotation) bounds the set of possible subtypes.
 * But for "unsafe" base types -- most importantly {@link java.lang.Object}, used
 * for "untyped" values; see
 * {@link DefaultBaseTypeLimitingValidator.UnsafeBaseTypes} for full list --
 * default instance ({@link #instance}) only allows:
 *<ul>
 * <li>Registered subtypes (with {@code ObjectMapper.registerSubtypes()} or
 *   {@code @Union} annotation). NOTE: for {@link java.lang.Object} this means all
 *   subtypes registered with {@code registerSubtypes()}, including ones registered
 *   for other type hierarchies: schema may name any of them.
 *  </li>
 * <li>Types known to be safe, see {@link PolymorphicTypeValidator#isKnownSafeType}:
 *   JDK scalar and value types, enum types, and arrays and {@code java.util}
 *   container types (whose element types are validated the same way).
 *   NOTE: this means schema may name any enum type, which then gets initialized
 *   (including its static initializers, if any).
 *  </li>
 *</ul>
 * Schema-provided type ids for other types are not used for "untyped" values
 * ({@link java.lang.Object}), which are read as "natural" types ({@code Map},
 * {@code List}, {@code String} and so on) instead, same as if no class with the
 * name existed. This prevents schema from being used for instantiating arbitrary
 * classes, important if schema may come from an untrusted source (like writer
 * schema included in Avro container files).
 * Same for {@link java.io.Serializable}, which is also read as "untyped" by default.
 * For other "unsafe" base types (like {@link java.lang.Comparable} with
 * {@code @Union}), such type ids are handled like unknown type ids (which
 * usually fails).
 *<p>
 * NOTE: for {@link java.lang.Object}, type ids denied by any configured validator
 * (not just this one) are read as "natural" types, as are malformed type ids.
 *<p>
 * To allow all subtypes (behavior before 2.24), configure {@link #forTrustedSchemas()}
 * instead (with {@code AvroMapper.builder().polymorphicTypeValidator(...)}): this
 * is only safe if all schemas used for reading are trusted. Alternatively configure
 * a custom validator: for example one built with
 * {@code BasicPolymorphicTypeValidator.builder().allowIfSubTypeIsKnownSafe()},
 * with additional rules for allowed subtypes. Note that registered subtypes are only
 * allowed implicitly by this validator: custom validators need to allow them as well.
 *<p>
 * NOTE: only configured by default for {@link AvroMapper} (all constructors and
 * builders): a plain {@code ObjectMapper} with {@link AvroFactory} (and
 * {@code AvroModule}) needs it configured explicitly, with
 * {@code ObjectMapper.setPolymorphicTypeValidator()}.
 *<p>
 * NOTE: as the default validator of {@code AvroMapper}, also used for other
 * polymorphic handling, like {@code @JsonTypeInfo(use = Id.CLASS)} on a property of an
 * "unsafe" base type: there, only types known to be safe are allowed (registered
 * subtypes are only allowed for type ids from schema).
 *
 * @since 2.24
 */
public final class AvroSubTypeValidator
    extends PolymorphicTypeValidator.Base
{
    private static final long serialVersionUID = 1L;

    /**
     * Default instance: only allows registered subtypes and types known to
     * be safe for "unsafe" base types (like {@link java.lang.Object}).
     *
     * @since 2.24
     */
    public final static AvroSubTypeValidator instance = new AvroSubTypeValidator(true,
            Collections.emptySet());

    /**
     * Instance that allows all subtypes, see {@link #forTrustedSchemas()}.
     *
     * @since 2.24
     */
    private final static AvroSubTypeValidator TRUSTED_SCHEMAS = new AvroSubTypeValidator(false,
            Collections.emptySet());

    /**
     * Whether subtypes of "unsafe" base types are limited.
     *
     * @since 2.24
     */
    private final boolean _limitUnsafeBaseTypes;

    /**
     * Names of classes of registered subtypes.
     *
     * @since 2.24
     */
    private final Set<String> _registeredSubTypes;

    /**
     * @since 2.24
     */
    private AvroSubTypeValidator(boolean limitUnsafeBaseTypes, Set<String> registeredSubTypes) {
        _limitUnsafeBaseTypes = limitUnsafeBaseTypes;
        _registeredSubTypes = registeredSubTypes;
    }

    /**
     * Accessor for validator that allows all subtypes for all base types
     * (behavior before 2.24): only safe to use if all schemas used for reading
     * are trusted.
     *
     * @since 2.24
     */
    public static AvroSubTypeValidator forTrustedSchemas() {
        return TRUSTED_SCHEMAS;
    }

    /**
     * Factory method for constructing validator that also allows given
     * registered subtypes.
     *
     * @since 2.24
     */
    AvroSubTypeValidator withRegisteredSubTypes(Collection<NamedType> subTypes) {
        if (!_limitUnsafeBaseTypes || (subTypes == null) || subTypes.isEmpty()) {
            return this;
        }
        Set<String> names = new HashSet<>(_registeredSubTypes);
        for (NamedType t : subTypes) {
            names.add(t.getType().getName());
        }
        return new AvroSubTypeValidator(_limitUnsafeBaseTypes, names);
    }

    @Override
    public Validity validateBaseType(MapperConfig<?> config, JavaType baseType) {
        return _isLimited(baseType) ? Validity.INDETERMINATE : Validity.ALLOWED;
    }

    @Override
    public Validity validateSubClassName(MapperConfig<?> config,
            JavaType baseType, String subClassName) {
        if (!_isLimited(baseType) || _registeredSubTypes.contains(subClassName)) {
            return Validity.ALLOWED;
        }
        return Validity.INDETERMINATE;
    }

    @Override
    public Validity validateSubType(MapperConfig<?> config, JavaType baseType,
            JavaType subType) {
        if (!_isLimited(baseType)) {
            return Validity.ALLOWED;
        }
        // Only check class named by type id itself (element type for arrays): element
        // types of arrays and type parameters are validated separately (with this
        // validator) by `DatabindContext.resolveAndValidateSubType()`, so may also be
        // registered subtypes
        Class<?> raw = subType.getRawClass();
        while (raw.isArray()) {
            raw = raw.getComponentType();
        }
        if (_registeredSubTypes.contains(raw.getName())
                || isKnownSafeType(config.constructType(raw))) {
            return Validity.ALLOWED;
        }
        return Validity.DENIED;
    }

    /**
     * @since 2.24
     */
    private boolean _isLimited(JavaType baseType) {
        return _limitUnsafeBaseTypes
                && DefaultBaseTypeLimitingValidator.UnsafeBaseTypes.instance
                    .isUnsafeBaseType(baseType.getRawClass());
    }
}
