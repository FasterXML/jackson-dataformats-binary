package tools.jackson.dataformat.avro;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.avro.Schema;
import org.apache.avro.SchemaCompatibility;
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType;
import org.apache.avro.SchemaCompatibility.SchemaPairCompatibility;
import org.apache.avro.SchemaNormalization;

import tools.jackson.core.FormatSchema;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.dataformat.avro.deser.AvroReaderFactory;
import tools.jackson.dataformat.avro.deser.AvroStructureReader;

/**
 * Wrapper for Schema information needed to encode and decode Avro-format
 * data.
 */
public class AvroSchema implements FormatSchema
{
    /**
     * Format type id used by Jackson components to refer to Avro Format.
     */
    public final static String TYPE_ID = "avro";

    /**
     * Schema that was used for writing the data to decode; for simple instance
     * used for reading as well (reader schema).
     */
    protected final Schema _writerSchema;

    /**
     * Lazily instantiated value reader for this schema.
     */
    protected final AtomicReference<AvroStructureReader> _reader = new AtomicReference<>();

    /**
     * Lazily calculated fingerprint of the writer schema; only valid once
     * {@link #_writerFingerprintSet} is {@code true}.
     *
     * @since 3.4
     */
    private long _writerFingerprint;

    /**
     * Written after {@link #_writerFingerprint} and read before it, to make it visible.
     *
     * @since 3.4
     */
    private volatile boolean _writerFingerprintSet;

    /**
     * Outcomes of resolving type ids (as used by {@link AvroStructureReader}s of
     * this schema) into names of Java classes, separately for each ClassLoader
     * used for lookups (weakly referenced): see {@link #resolveTypeId}.
     * Access must be synchronized.
     *
     * @since 3.1.9
     */
    private final Map<ClassLoader, ResolvedTypeIds> _typeIdsByLoader = new WeakHashMap<>(4);

    /**
     * Most recently used entry of {@link #_typeIdsByLoader}, to avoid
     * synchronized access in the common case of a single ClassLoader.
     *
     * @since 3.1.9
     */
    private volatile ResolvedTypeIds _recentTypeIds;

    public AvroSchema(Schema asch)
    {
        _writerSchema = asch;
    }

    /**
     * Method that will consider this schema instance (used as so-called "Writer Schema"),
     * and specified "Reader Schema" instance, and will either construct a new schema
     * with appropriate translations, to use for reading (if reader and writer schemas are
     * not same); or, if schemas are the same, return `this`.
     *<p>
     * Note that neither `this` instance nor `readerSchema` is ever modified: if an altered
     * version is needed, a new schema object will be constructed.
     *<p>
     * NOTE: this is a relatively expensive operation due to validation (although significant
     *  part of cost is deferred until the first call to {@link #getReader}) so it is recommended
     *  that these instances are reused whenever possible.
     *
     * @param readerSchema "Reader Schema" to use (in Avro terms): schema that specified how
     *    reader wants to see the data; specifies part of translation needed along with this
     *    schema (which would be "Writer Schema" in Avro terms).
     *
     * @throws DatabindException If given reader schema is incompatible with (writer-)
     *     schema this instance was constructed with, 
     */
    public AvroSchema withReaderSchema(AvroSchema readerSchema)
        throws DatabindException
    {
        Schema w = _writerSchema;
        Schema r = readerSchema.getAvroSchema();

        if (r.equals(w)) {
            return this;
        }
        // First: apply simple renamings:
        w = Schema.applyAliases(w, r);

        // and then use Avro std lib to validate compatibility

        // 16-Jun-2017, tatu: First, a very common case is for Record names not
        //   to match; so let's check that first
        if (r.getType() == w.getType()) {
            if (!_schemaNamesEqual(w, r)) {
                throw DatabindException.from((JsonParser) null, String.format(
"Incompatible writer/reader schemas: root %ss have different names (\"%s\" vs \"%s\"), no match via aliases",
r.getType().getName(), w.getFullName(), r.getFullName()));
            }
        }
        
        SchemaPairCompatibility comp;
        try {
            comp = SchemaCompatibility.checkReaderWriterCompatibility(r, w);
        } catch (Exception e) {
            throw DatabindException.from((JsonParser) null, String.format(
                    "Failed to resolve given writer/reader schemas, problem: (%s) %s",
                    e.getClass().getName(), e.getMessage()));
        }
        if (comp.getType() != SchemaCompatibilityType.COMPATIBLE) {
            throw DatabindException.from((JsonParser) null, String.format("Incompatible writer/reader schemas: %s",
                    comp.getDescription()));
        }
        return Resolving.create(w, r, _fingerprintSchema());
    }

    private boolean _schemaNamesEqual(Schema w, Schema r)
    {
        final String wname = w.getFullName();
        final String rname = r.getFullName();

        if ((wname == rname) ||
                ((wname != null) && wname.equals(rname))) {
            return true;
        }

        // but may also have alias. NOTE! Avro lib itself does this, and we rely
        // on it, but basically only `NamedSchema` do NOT throw exception. But
        // we have no way of checking -- need to trust other cases bail out before
        // this (which they do). Unclean but... that's avrolib for you.
        Set<String> aliases = r.getAliases();
        return aliases.contains(wname);
    }

    /**
     * Similar to {@link #withReaderSchema} but will NOT verify compatibility of schemas:
     * this means that certain problems (such as missing default value for a newly added
     * field) that would be caught at construction may be surfaced later when using
     * schema. This is, however, sometimes necessary to work around potential BUT NOT ACTUAL
     * problems.
     */
    public AvroSchema withUnsafeReaderSchema(AvroSchema readerSchema)
        throws DatabindException
    {
        Schema w = _writerSchema;
        Schema r = readerSchema.getAvroSchema();

        if (r.equals(w)) {
            return this;
        }
        w = Schema.applyAliases(w, r);
        return Resolving.create(w, r, _fingerprintSchema());
    }

    @Override
    public String getSchemaType() {
        return TYPE_ID;
    }

    /**
     * Accessor for "writer schema" contained in this instance.
     */
    public Schema getAvroSchema() { return _writerSchema; }

    /**
     * Accessor for the 64-bit ("CRC-64-AVRO") fingerprint of the writer schema: the one
     * that the header of Avro "Single Object Encoding" contains. With a reader schema,
     * it is that of the writer schema as given (without aliases of the reader schema).
     *
     * @since 3.4
     */
    public long getWriterFingerprint()
    {
        // Racy but benign: concurrent calls would calculate the same value
        if (!_writerFingerprintSet) {
            _writerFingerprint = SchemaNormalization.parsingFingerprint64(_fingerprintSchema());
            _writerFingerprintSet = true;
        }
        return _writerFingerprint;
    }

    /**
     * Accessor for the writer schema whose fingerprint {@link #getWriterFingerprint()}
     * returns.
     *
     * @since 3.4
     */
    Schema _fingerprintSchema() {
        return _writerSchema;
    }

    /*
    /**********************************************************************
    /* Factory methods
    /**********************************************************************
     */

    /**
     * Method for translating type id from this schema into one with name of the
     * actual Java class: names of record, enum and fixed schemas use dot as the
     * separator between enclosing and nested class ({@code package.Outer.Inner})
     * so need to probe to find the class ({@code package.Outer$Inner}).
     *<p>
     * Outcomes of lookups (both class found and not found) are retained, as
     * probing is costly; especially when there is no class to find, common when
     * binding as "untyped". But since whether class is found may depend on context
     * ClassLoader, outcomes are only used for the ClassLoader they were
     * produced with: lookup with another one is done from scratch.
     *
     * @return Type id with name of class found, if any; {@code typeId} itself otherwise
     *
     * @since 3.1.9
     */
    String resolveTypeId(String typeId)
    {
        final ClassLoader loader = AvroTypeIdClassNames.lookupClassLoader();
        // Without ClassLoader to associate outcome with, cannot retain
        if (loader == null) {
            final String resolved = AvroTypeIdClassNames.resolve(typeId);
            return (resolved == null) ? typeId : resolved;
        }
        ResolvedTypeIds typeIds = _recentTypeIds;
        if ((typeIds == null) || !typeIds.isFor(loader)) {
            synchronized (_typeIdsByLoader) {
                typeIds = _typeIdsByLoader.get(loader);
                if (typeIds == null) {
                    typeIds = new ResolvedTypeIds(loader);
                    _typeIdsByLoader.put(loader, typeIds);
                }
            }
            _recentTypeIds = typeIds;
        }
        return typeIds.resolve(typeId);
    }

    /**
     * Outcomes of resolving type ids using specific context ClassLoader: type ids
     * mapped to ones with name of the class found, or to themselves if none
     * was (or if type id is not one to probe for).
     * ClassLoader is only weakly referenced, and only type ids (not classes)
     * retained, to avoid preventing its garbage collection.
     * Size bounded by number of types schema has.
     */
    private final static class ResolvedTypeIds
    {
        private final WeakReference<ClassLoader> _loader;

        private final ConcurrentHashMap<String, String> _resolved = new ConcurrentHashMap<>();

        ResolvedTypeIds(ClassLoader loader) {
            _loader = new WeakReference<>(loader);
        }

        // NOTE: `loader` must not be null (reference may have been cleared)
        boolean isFor(ClassLoader loader) {
            return _loader.get() == loader;
        }

        // NOTE: must be called with ClassLoader this instance is for
        // as the context ClassLoader (or without one, if for that of module)
        String resolve(String typeId) {
            String resolved = _resolved.get(typeId);
            if (resolved == null) {
                resolved = AvroTypeIdClassNames.resolve(typeId);
                if (resolved == null) {
                    resolved = typeId;
                }
                _resolved.put(typeId, resolved);
            }
            return resolved;
        }
    }

    public AvroStructureReader getReader()
    {
        AvroStructureReader r = _reader.get();
        if (r == null) {
            r = _constructReader();
            _reader.set(r);
        }
        return r;
    }

    protected AvroStructureReader _constructReader() {
        return AvroReaderFactory.createFor(_writerSchema);
    }

    /*
    /**********************************************************************
    /* Standard method overrides
    /**********************************************************************
     */

    @Override
    public String toString() {
        return String.format("{AvroSchema: name=%s}", _writerSchema.getFullName());
    }

    @Override
    public int hashCode() {
        return _writerSchema.hashCode();
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) return true;
        if ((o == null) || o.getClass() != getClass()) return false;
        AvroSchema other = (AvroSchema) o;
        return _writerSchema.equals(other._writerSchema);
    }

    /*
    /**********************************************************************
    /* Specialized sub-class(es), helper classes
    /**********************************************************************
     */

    /**
     * Sub-class that does writer-to-reader conversion by using "resolving decoder"
     * (by avro codec) on top of binary codec, exposing content using (reader) schema
     * this instance was configured with.
     */
    private final static class Resolving extends AvroSchema
    {
        private final Schema _readerSchema;

        /**
         * Writer schema as given, before aliases of the reader schema were applied:
         * needed for calculating its fingerprint.
         *
         * @since 3.4
         */
        private final Schema _originalWriterSchema;

        /**
         * @since 3.4
         */
        public Resolving(Schema writer, Schema reader, Schema originalWriter)
        {
            super(writer);
            _readerSchema = reader;
            _originalWriterSchema = originalWriter;
        }

        /**
         * @since 3.4
         */
        public static Resolving create(Schema writer, Schema reader, Schema originalWriter) {
            return new Resolving(writer, reader, originalWriter);
        }

        /**
         * @since 3.4
         */
        @Override
        Schema _fingerprintSchema() {
            return _originalWriterSchema;
        }

        @Override
        protected AvroStructureReader _constructReader() {
            return AvroReaderFactory.createFor(_writerSchema, _readerSchema);
        }

        /*
        /**********************************************************************
        /* Standard method overrides
        /**********************************************************************
         */

        @Override
        public String toString() {
            return String.format("{AvroSchema.Resolving: name=%s}", _writerSchema.getFullName());
        }

        @Override
        public int hashCode() {
            return super.hashCode() ^ _readerSchema.hashCode()
                    ^ _originalWriterSchema.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            if (o == this) return true;
            if ((o == null) || o.getClass() != getClass()) return false;
            Resolving other = (Resolving) o;
            return _writerSchema.equals(other._writerSchema)
                    && _readerSchema.equals(other._readerSchema)
                    && _originalWriterSchema.equals(other._originalWriterSchema);
        }
    }
}
