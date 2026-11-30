package tools.jackson.dataformat.avro.deser;

import java.io.IOException;

import tools.jackson.core.JsonToken;
import tools.jackson.core.sym.PropertyNameMatcher;

/**
 * Context used at root level; basically just a container
 * over actual {@link AvroStructureReader}.
 */
public class RootReader extends AvroReadContext
{
    private final AvroParserImpl _parser;
    private final AvroStructureReader _valueReader;

    /**
     * Fingerprint of the writer schema, if each root-level value is expected to
     * have Avro "Single Object Encoding" header; {@code null} if not.
     *
     * @since 3.4
     */
    private final Long _singleObjectFingerprint;

    /**
     * @deprecated Since 3.4 use {@link #RootReader(AvroParserImpl, AvroStructureReader, Long)}
     */
    @Deprecated // since 3.4
    public RootReader(AvroParserImpl parser,
            AvroStructureReader valueReader) {
        this(parser, valueReader, null);
    }

    /**
     * @param singleObjectFingerprint Fingerprint of the writer schema, if each root-level
     *    value is expected to have Avro "Single Object Encoding" header; {@code null} if not
     *
     * @since 3.4
     */
    public RootReader(AvroParserImpl parser,
            AvroStructureReader valueReader, Long singleObjectFingerprint) {
        super(null, null);
        _type = TYPE_ROOT;
        _parser = parser;
        _valueReader = valueReader;
        _singleObjectFingerprint = singleObjectFingerprint;
    }

    @Override
    public JsonToken nextToken() throws IOException {
        // First: possibly we are at end. Could theoretically check against
        // empty streams but...
        if (_parser.checkInputEnd()) {
            // 26-Aug-2019, tatu: As per [dataformats-binary#177], 0-field Records consume
            //    no content, and if so we MUST NOT indicate end-of-content:
            // [dataformats-binary#343]: unless each value has a header
            if ((_singleObjectFingerprint != null) || !_valueReader.consumesNoContent()) {
                return null;
            }
        }
        if (_singleObjectFingerprint != null) {
            _parser._readSingleObjectHeader(_singleObjectFingerprint);
        }
        return _valueReader.newReader(this, _parser).nextToken();
    }

    @Override
    public void skipValue(AvroParserImpl parser) throws IOException {
        throw new UnsupportedOperationException();
    }

    @Override
    public void appendDesc(StringBuilder sb) {
        sb.append("/");
    }

    @Override
    public String nextName() throws IOException {
        // Could create etc, but realistically no names at root level so:
        return null;
//        return _valueReader.newReader(this, _parser).nextFieldName();
    }

    @Override
    public int nextNameMatch(PropertyNameMatcher matcher) throws IOException {
        return PropertyNameMatcher.MATCH_ODD_TOKEN;
    }
    
    @Override
    public String getTypeId() {
        return _valueReader.getTypeId();
    }
}
