/*
 * Copyright 2012-2016 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at:
 *
 *     http://aws.amazon.com/apache2.0/
 *
 * or in the "license" file accompanying this file. This file is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */

package tools.jackson.dataformat.ion;

import java.io.Closeable;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;

import tools.jackson.core.*;
import tools.jackson.core.base.ParserMinimalBase;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.util.SimpleStreamReadContext;
import tools.jackson.core.util.JacksonFeatureSet;

import com.amazon.ion.*;

/**
 * Implementation of {@link JsonParser} that will use an underlying
 * {@link IonReader} as actual parser, and camouflage it as json parser.
 * Will not expose all Ion info (specifically, annotations)
 */
public class IonParser
    extends ParserMinimalBase
{
    protected final static JacksonFeatureSet<StreamReadCapability> ION_READ_CAPABILITIES
        = DEFAULT_READ_CAPABILITIES.with(StreamReadCapability.EXACT_FLOATS);

    /*
    /**********************************************************************
    /* Basic configuration
    /**********************************************************************
     */

    protected final IonReader _reader;

    private final IonSystem _system;

    /**
     * Bit flag composed of bits that indicate which
     * {@link IonReadFeature}s are enabled.
     */
    protected int _formatFeatures;

    /*
    /**********************************************************************
    /* State
    /**********************************************************************
     */

    /**
     * Information about context in structure hierarchy
     */
    protected SimpleStreamReadContext _streamReadContext;

    /**
     * Type of value token we have; used to temporarily hold information
     * when pointing to field name
     */
    protected JsonToken _valueToken;

    /**
     * Marker set when copying current value as {@code IonValue} fails: underlying
     * {@link IonReader} may then be left part-way into the value, out of sync with
     * parser state, so parser must not be used for further reads.
     *
     * @since 3.1.9
     */
    private boolean _ionValueCopyFailed;

    /*
    /**********************************************************************
    /* Construction
    /**********************************************************************
     */

    public IonParser(ObjectReadContext readCtxt, IOContext ioCtxt,
            int streamReadFeatures, int formatFeatures,
            IonReader r, IonSystem system)
    {
        super(readCtxt, ioCtxt, streamReadFeatures);
        _reader = r;
        _formatFeatures = formatFeatures;
        // No DupDetector in use (yet?)
        _streamReadContext = SimpleStreamReadContext.createRootContext(-1, -1, null);
        _system = system;
        // [dataformats-binary#436]: If IonReader is already positioned at a value,
        // initialize current token to reflect that state
        IonType type = r.getType();
        if (type != null) {
            _updateToken(_tokenFromType(type));
        }
    }

    @Override
    public Version version() {
        return PackageVersion.VERSION;
    }

    /**
     * Accessor for {@link IonSystem} this parser instance was construted
     * with
     *
     * @return {@link IonSystem} instance
     *
     * @since 2.12.2
     */
    public IonSystem getIonSystem() {
        return _system;
    }

    /**
     * Accessor needed for testing
     */
    public IOContext ioContext() {
        return _ioContext;
    }

    /*
    /**********************************************************************
    /* Capability, config introspection
    /**********************************************************************
     */

    @Override
    public boolean canReadTypeId() {
        // yes, Ion got 'em
        // 31-Mar-2021, manaigrn: but we might want to ignore them as per [dataformats-binary#270]
        return IonReadFeature.USE_NATIVE_TYPE_ID.enabledIn(_formatFeatures);
    }

    @Override
    public boolean hasStringCharacters() {
        //This is always false because getText() is more efficient than getTextCharacters().
        // See the javadoc for JsonParser.hasTextCharacters().
        return false;
    }

    @Override
    public JacksonFeatureSet<StreamReadCapability> streamReadCapabilities() {
        return ION_READ_CAPABILITIES;
    }

    // @since 3.2
    // Ion format does not intern property names
    @Override
    public boolean willInternPropertyNames() {
        return false;
    }

    /*
    /**********************************************************************
    /* JsonParser implementation: input state handling
    /**********************************************************************
     */

    // Default close() is fine:
    // public void close() { }

    @Override
    protected void _closeInput() throws IOException {
        // should only close if manage the resource
        if (_ioContext.isResourceManaged()) {
            Object src = _ioContext.contentReference().getRawContent();
            if (src instanceof Closeable closeable) {
                try {
                    closeable.close();
                } catch (IOException e) {
                    throw _wrapIOFailure(e);
                }
            }
        }
    }

    @Override
    protected void _releaseBuffers() { }

    @Override
    public IonReader streamReadInputSource() {
        return _reader;
    }

    /*
    /**********************************************************************
    /* JsonParser implementation: Text value access
    /**********************************************************************
     */

    @Override
    public String getString() throws JacksonException
    {
         if (_currToken != null) { // null only before/after document
            switch (_currToken) {
            case PROPERTY_NAME:
                return currentName();
            case VALUE_STRING:
                final String str;
                try {
                    str = _reader.stringValue();
                } catch (IonException e) {
                    return _reportCorruptContent(e);
                }
                // Null values are exposed as VALUE_NULL, so non-null STRING/SYMBOL
                // must have text: if not (like with corrupt Symbol), fail
                if (str == null) {
                    throw _constructReadException(
                            "Corrupt content to decode; underlying `IonReader` returned `null` text for non-null %s value",
                            _reader.getType());
                }
                // [dataformats-binary#358]: verify maximum String length
                _streamReadConstraints.validateStringLength(str.length());
                return str;
            case VALUE_NUMBER_INT:
            case VALUE_NUMBER_FLOAT:
                Number n = _getNumberValue();
                return (n == null) ? null : n.toString();
            // Some special cases here:
            case VALUE_EMBEDDED_OBJECT:
                if (_reader.getType() == IonType.TIMESTAMP) {
                    Timestamp ts = _timestampFromIonReader();
                    if (ts != null) {
                        return ts.toString();
                    }
                }
                // How about CLOB?
                break;
            default:
            }
            return _currToken.asString();
        }
        return null;
    }

    @Override
    public char[] getStringCharacters() throws JacksonException {
        String str = getString();
        return (str == null) ? null : str.toCharArray();
    }

    @Override
    public int getStringLength() throws JacksonException {
        String str = getString();
        return (str == null) ? 0 : str.length();
    }

    @Override
    public int getStringOffset() throws JacksonException {
        return 0;
    }

    /*
    /**********************************************************************
    /* JsonParser implementation: Numeric value access
    /**********************************************************************
     */

    @Override
    public BigInteger getBigIntegerValue() throws JacksonException {
        _verifyIsNumberToken();
        return _getBigIntegerValue();
    }

    // @since 2.17
    private BigInteger _getBigIntegerValue() throws JacksonException {
        try {
            final BigInteger v = _reader.bigIntegerValue();
            // [dataformats-binary#696]: Enforce maxNumberLength against
            // unsigned-magnitude byte length, matching CBOR/Smile/Avro codecs
            // which validate raw 2's-complement payload byte length.
            if (v != null) {
                _streamReadConstraints.validateIntegerLength((v.bitLength() + 7) >> 3);
            }
            return v;
        } catch (IonException e) {
            return _reportCorruptNumber(e);
        }
    }

    @Override
    public BigDecimal getDecimalValue() throws JacksonException {
        _verifyIsNumberToken();
        final BigDecimal v = _getBigDecimalValue();
        // [dataformats-binary#940]: limit scale of exposed `BigDecimal`s
        return (v == null) ? null : _validateBigDecimalScale(v);
    }

    // @since 2.17
    private BigDecimal _getBigDecimalValue() throws JacksonException {
        try {
            final BigDecimal v = _reader.bigDecimalValue();
            // [dataformats-binary#696]: Enforce maxNumberLength against the
            // unscaled value's unsigned-magnitude byte length, matching
            // CBOR/Smile/Avro codecs which validate raw 2's-complement payload
            // byte length.
            if (v != null) {
                _streamReadConstraints.validateFPLength((v.unscaledValue().bitLength() + 7) >> 3);
            }
            return v;
        } catch (IonException e) {
            return _reportCorruptNumber(e);
        }
    }

    @Override
    public double getDoubleValue() throws JacksonException {
        _verifyIsNumberToken();
        return _getDoubleValue();
    }

    // @since 2.17
    private double _getDoubleValue() throws JacksonException {
        try {
            return _reader.doubleValue();
        } catch (IonException e) {
            return _reportCorruptNumber(e);
        }
    }

    @Override
    public float getFloatValue() throws JacksonException {
        _verifyIsNumberToken();
        // 04-May-2024, tatu: May seem odd but Ion really does not
        //   expose 32-bit floats even if it MAY use them internally
        //   for encoding. So:
        return (float) _getDoubleValue();
    }

    @Override
    public int getIntValue() throws JacksonException {
        _verifyIsNumberToken();
        return _getIntValue();
    }

    // @since 2.17
    private int _getIntValue() throws JacksonException {
        try {
            NumberType numberType = getNumberType();
            if (numberType == NumberType.LONG) {
                int result = _reader.intValue();
                if ((long) result != _reader.longValue()) {
                    _reportOverflowInt();
                }
                return result;
            }
            if (numberType == NumberType.BIG_INTEGER) {
                BigInteger bigInteger = _reader.bigIntegerValue();
                if (BI_MIN_INT.compareTo(bigInteger) > 0 || BI_MAX_INT.compareTo(bigInteger) < 0) {
                    _reportOverflowInt();
                }
                return bigInteger.intValue();
            }
            return _reader.intValue();
        } catch (IonException e) {
            return _reportCorruptNumber(e);
        }
    }

    @Override
    public long getLongValue() throws JacksonException {
        _verifyIsNumberToken();
        return _getLongValue();
    }

    private long _getLongValue() throws JacksonException {
        try {
            if (getNumberType() == NumberType.BIG_INTEGER) {
                BigInteger bigInteger = _reader.bigIntegerValue();
                if (BI_MIN_LONG.compareTo(bigInteger) > 0 || BI_MAX_LONG.compareTo(bigInteger) < 0) {
                    _reportOverflowLong();
                }
                return bigInteger.longValue();
            }
            return _reader.longValue();
        } catch (IonException e) {
            return _reportCorruptNumber(e);
        }
    }

    // @since 2.17
    private void _verifyIsNumberToken() throws JacksonException
    {
        if (_currToken != JsonToken.VALUE_NUMBER_INT && _currToken != JsonToken.VALUE_NUMBER_FLOAT) {
            // Same as `ParserBase._parseNumericValue()` exception:
            throw _constructReadException("Current token (%s) not numeric, can not use numeric value accessors",
                    _currToken);
        }
    }

    @Override
    public NumberType getNumberType() throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_NUMBER_INT
                || _currToken == JsonToken.VALUE_NUMBER_FLOAT
                // 30-Dec-2023, tatu: This is odd, but some current tests seem to
                //    expect this case to work when creating `IonParser` from `IonReader`,
                //    which does not seem to work without work-around like this:
                || ((_currToken == null) && !isClosed())) {
            IonType type = _reader.getType();
            if (type != null) {
                // Hmmh. Looks like Ion gives little bit looser definition here;
                // harder to pin down exact type. But let's try some checks still.
                switch (type) {
                case DECIMAL:
                    //Ion decimals can be arbitrary precision, need to read as big decimal
                    return NumberType.BIG_DECIMAL;
                case INT:
                    final IntegerSize size;
                    try {
                        size = _reader.getIntegerSize();
                    } catch (IonException e) {
                        return _reportCorruptNumber(e);
                    }
                    if (size == null) {
                        _reportError("Current token (%s) not integer", _currToken);
                    }
                    switch (size) {
                    case INT:
                        return NumberType.INT;
                    case LONG:
                        return NumberType.LONG;
                    default:
                        return NumberType.BIG_INTEGER;
                    }
                case FLOAT:
                    // 04-May-2024, tatu: Ion really does not expose 32-bit floats, so:
                    return NumberType.DOUBLE;
                default:
                }
            }
        }
        return null;
    }

    @Override // since 2.17
    public NumberTypeFP getNumberTypeFP() throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_NUMBER_FLOAT) {
            final IonType type = _reader.getType();
            if (type == IonType.FLOAT) {
                // 06-Jan-2024, tatu: Existing code maps Ion `FLOAT` into Java
                //    `float`. But code in `IonReader` suggests `Double` might
                //    be more accurate mapping... odd.
                // 04-May-2024, tatu: Ion really does not expose 32-bit floats;
                //    must expose as 64-bit here too
                return NumberTypeFP.DOUBLE64;
            }
            if (type == IonType.DECIMAL) {
                // 06-Jan-2024, tatu: Seems like `DECIMAL` is expected to map
                //    to `BigDecimal`, as per existing code so:
                return NumberTypeFP.BIG_DECIMAL;
            }
        }
        return NumberTypeFP.UNKNOWN;
    }

    @Override
    public Number getNumberValue() throws JacksonException
    {
        final Number n = _getNumberValue();
        // [dataformats-binary#940]: limit scale of exposed `BigDecimal`s
        return (n instanceof BigDecimal bd) ? _validateBigDecimalScale(bd) : n;
    }

    /**
     * Accessor for number value without checking scale of {@link BigDecimal}s:
     * for internal use where value itself is not exposed to caller, such as
     * {@link #getString()}.
     *
     * @since 3.4
     */
    private Number _getNumberValue() throws JacksonException
    {
        NumberType nt = getNumberType();
        if (nt != null) {
            switch (nt) {
            case INT:
                return _getIntValue();
            case LONG:
                return _getLongValue();
            case FLOAT:
                return (float) _getDoubleValue();
            case DOUBLE:
                return _getDoubleValue();
            case BIG_DECIMAL:
                return _getBigDecimalValue();
            case BIG_INTEGER:
                return _getBigIntegerValue();
            }
        }
        return null;
    }

    @Override
    public final Number getNumberValueExact() throws JacksonException {
        return getNumberValue();
    }

    // @TODO -- 27-Jun-2020, tatu: 3.0 requires parser implementations to define
    //  and I _think_ this should be implemented, assuming Ion allows some Not-a-Number
    //  values for floating-point types?
    @Override
    public boolean isNaN() throws JacksonException {
        return false;
    }

    /*
    /**********************************************************************
    /* JsonParser implementation: Access to other (non-text/number) values
    /**********************************************************************
     */

    @Override
    public byte[] getBinaryValue(Base64Variant arg0) throws JacksonException
    {
        final IonType type = _reader.getType();
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT && type != null) {
            switch (type) {
            case BLOB:
            case CLOB: // looks like CLOBs are much like BLOBs...
                return _bytesFromIonReader();
            default:
            }
        }
        // 19-Jan-2010, tatus: how about base64 encoded Strings? Should we allow
        //    automatic decoding here?
        return null;
    }

    @SuppressWarnings("resource")
    private IonValue getIonValue() throws JacksonException {
        if (_system == null) {
            throw new IllegalStateException("This "+getClass().getSimpleName()+" instance cannot be used for IonValue mapping");
        }
        // [dataformats-binary#911]: need a current value
        if (_reader.getType() == null) {
            throw _constructReadException("No current value to read as `IonValue`");
        }
        IonList l = _system.newEmptyList();
        IonWriter writer = _system.newWriter(l);
        _copyValue(writer);
        // [dataformats-binary#911]: only after successful copy, so that failure
        // does not change current token
        _updateToken(JsonToken.VALUE_EMBEDDED_OBJECT);
        IonValue v = l.get(0);
        v.removeFromContainer();

        if (!IonReadFeature.READ_NULL_AS_IONVALUE.enabledIn(_formatFeatures)) {
            // 2025-04-11, seadbrane: The default is to read 'null' as an Ion Null object.
            // However, there is no way to determine from the serialized ion data if a 'null'
            // was an IonNullValue or a 'null' container type such as IonNullStruct or IonNullList.
            // So if READ_NULL_AS_IONVALUE is disabled, then return 'null' if the _valueToken
            // is 'null' and the Ion value read is not container type already.
            if (v.isNullValue() && _valueToken == JsonToken.VALUE_NULL && !IonType.isContainer(v.getType())) {
                return null;
            }
        }
        return v;
    }

    // [dataformats-binary#911]: copy the current value one container level at
    // a time, instead of `IonWriter.writeValue(IonReader)` for the whole subtree,
    // so that nesting depth is validated as with `nextToken()`
    private void _copyValue(IonWriter writer) throws JacksonException {
        final int startDepth = _reader.getDepth();
        final int baseDepth = _streamReadContext.getNestingDepth() - startDepth;
        boolean completed = false;
        try {
            IonType type = _reader.getType();
            while (true) {
                if (type == null) { // end of container
                    _reader.stepOut();
                    writer.stepOut();
                    if (_reader.getDepth() == startDepth) {
                        break;
                    }
                } else if (IonType.isContainer(type) && !_reader.isNullValue()) {
                    // validate before stepping in, as `nextToken()` does
                    _streamReadConstraints.validateNestingDepth(baseDepth + _reader.getDepth() + 1);
                    _copyNameAndAnnotations(writer);
                    writer.stepIn(type);
                    _reader.stepIn();
                } else {
                    _copyNameAndAnnotations(writer);
                    _copyScalarValue(writer, type);
                    if (_reader.getDepth() == startDepth) {
                        break;
                    }
                }
                type = _reader.next();
            }
            completed = true;
        } catch (IonException e) {
            // as with `nextToken()`; may also wrap a constraint violation
            _reportCorruptContent(e);
        } catch (IOException e) {
            throw _wrapIOFailure(e);
        } finally {
            // On failure part-way into the value, reader is left there: not stepped
            // back out, as that would require reading rest of the value, and
            // constraint violations need to fail fast. Parser is not usable after
            // that. But if reader is still on the value (failure before stepping
            // in, or with scalar), parser state is as it was before the call.
            if (!completed && _reader.getDepth() != startDepth) {
                _ionValueCopyFailed = true;
            }
        }
    }

    private void _verifyIonValueCopyNotFailed() throws JacksonException {
        if (_ionValueCopyFailed) {
            throw _constructReadException(
"Parser not usable: earlier attempt to read value as `IonValue` failed, leaving parser in undefined state");
        }
    }

    // [dataformats-binary#358]: name length is validated as with `nextToken()`
    private void _copyNameAndAnnotations(IonWriter writer) throws JacksonException {
        if (writer.isInStruct()) {
            final SymbolToken name = _reader.getFieldNameSymbol();
            // Should not be null within Struct, but is for some corrupt Symbol ids
            if (name == null) {
                throw _constructReadException(
"Corrupt content to decode; underlying `IonReader` returned `null` field name within Struct");
            }
            _validateNameLength(name.getText());
            writer.setFieldNameSymbol(name);
        }
        writer.setTypeAnnotationSymbols(_reader.getTypeAnnotationSymbols());
    }

    // [dataformats-binary#358]: String length is validated as with `getString()`
    private void _copyScalarValue(IonWriter writer, IonType type) throws IOException {
        if (type == IonType.STRING) {
            final String text = _reader.stringValue();
            _validateStringLength(text);
            writer.writeString(text);
        } else if (type == IonType.SYMBOL) {
            // null for `null.symbol`, but also for corrupt Symbol [dataformats-binary#818]
            final SymbolToken symbol = _reader.symbolValue();
            _validateStringLength((symbol == null) ? null : symbol.getText());
            writer.writeSymbolToken(symbol);
        } else {
            writer.writeValue(_reader);
        }
    }

    // `null` if there is no name, or if text of Symbol not known
    private void _validateNameLength(String name) throws JacksonException {
        if (name != null) {
            _streamReadConstraints.validateNameLength(name.length());
        }
    }

    // `null` for Ion null values, or if text of Symbol not known
    private void _validateStringLength(String text) throws JacksonException {
        if (text != null) {
            _streamReadConstraints.validateStringLength(text.length());
        }
    }

    @Override
    public Object getEmbeddedObject() throws JacksonException {
        _verifyIonValueCopyNotFailed();
        // (no current value if already copied as `IonValue`: reader has moved past it)
        final IonType type = _reader.getType();
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT && type != null) {
            switch (type) {
            case TIMESTAMP:
                return _timestampFromIonReader();
            case BLOB:
            case CLOB:
                return _bytesFromIonReader();
            // What about CLOB?
            default:
            }
        }
        return getIonValue();
    }

    // @since 2.17
    private byte[] _bytesFromIonReader() throws JacksonException {
        return _reader.newBytes();
    }

    // @since 2.17
    private Timestamp _timestampFromIonReader() throws JacksonException {
        try {
            return _reader.timestampValue();
        } catch (IllegalArgumentException e) {
            throw _constructReadException(String.format(
                    "Invalid embedded TIMESTAMP value, problem: %s", e.getMessage()),
                    e);
        }
    }

    /*
    /**********************************************************************
    /* Public API, Native Ids (type, object)
    /**********************************************************************
     */

    /* getTypeId() wants to return a single type, but there may be multiple type annotations on an Ion value.
     * @see MultipleTypeIdResolver...
     * MultipleClassNameIdResolver#selectId
     */
    @Override
    public Object getTypeId() throws JacksonException {
        String[] typeAnnotations = getTypeAnnotations();
        // getTypeAnnotations signals "none" with an empty array, but getTypeId is allowed to return null
        return typeAnnotations.length == 0 ? null : typeAnnotations[0];
    }

    /*
    /**********************************************************************
    /* JsonParser implementation: traversal
    /**********************************************************************
     */

    @Override
    public TokenStreamLocation currentLocation() {
        return TokenStreamLocation.NA;
    }

    @Override
    public String currentName() throws JacksonException {
        return _streamReadContext.currentName();
    }

    @Override public TokenStreamContext streamReadContext() {  return _streamReadContext; }
    @Override public void assignCurrentValue(Object v) { _streamReadContext.assignCurrentValue(v); }
    @Override public Object currentValue() { return _streamReadContext.currentValue(); }

    @Override
    public TokenStreamLocation currentTokenLocation() {
        return TokenStreamLocation.NA;
    }

    @Override
    public JsonToken nextToken() throws JacksonException
    {
        // [dataformats-binary#911]: not after failed `IonValue` copy
        _verifyIonValueCopyNotFailed();
        // special case: if we return field name, we know value type, return it:
        if (_currToken == JsonToken.PROPERTY_NAME) {
            return _updateToken(_valueToken);
        }
        // also, when starting array/object, need to create new context
        if (_currToken == JsonToken.START_OBJECT) {
            _streamReadContext = _streamReadContext.createChildObjectContext(-1, -1);
            // [dataformats-binary#803]: verify nesting depth
            _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
            _reader.stepIn();
        } else if (_currToken == JsonToken.START_ARRAY) {
            _streamReadContext = _streamReadContext.createChildArrayContext(-1, -1);
            // [dataformats-binary#803]: verify nesting depth
            _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
            _reader.stepIn();
        }

        // any more tokens in this scope?
        IonType type = null;
        try {
            type = _reader.next();
        } catch (IonException e) {
            return _reportCorruptContent(e);

        }
        if (type == null) {
            if (_streamReadContext.inRoot()) { // EOF?
                _updateTokenToNull();
            } else {
                _streamReadContext = _streamReadContext.getParent();
                _updateToken(_reader.isInStruct() ? JsonToken.END_OBJECT : JsonToken.END_ARRAY);
                _reader.stepOut();
            }
            return _currToken;
        }
        // Structs have field names; need to keep track:
        boolean inStruct = !_streamReadContext.inRoot() && _reader.isInStruct();
        // (isInStruct can return true for the first value read if the reader
        // was created from an IonValue that has a parent container)
        final String name;
        try {
            // getFieldName() can throw an UnknownSymbolException if the text of the
            // field name symbol cannot be resolved.
            name = inStruct ? _reader.getFieldName() : null;
        } catch (IonException e) {
            return _reportCorruptContent(e);
        }
        // [dataformats-binary#358]: verify maximum name length
        _validateNameLength(name);
        _streamReadContext.setCurrentName(name);
        JsonToken t = _tokenFromType(type);
        // and return either field name first
        if (inStruct) {
            _valueToken = t;
            return _updateToken(JsonToken.PROPERTY_NAME);
        }
        // or just the value (for lists, root value)
        return _updateToken(t);
    }

    /**
     * @see tools.jackson.dataformat.ion.polymorphism.IonAnnotationTypeDeserializer
     */
    public String[] getTypeAnnotations() throws JacksonException {
        try {
            // Per its spec, will not return null
            return _reader.getTypeAnnotations();
        } catch (UnknownSymbolException e) {
            // IonReader.getTypeAnnotations() can throw an UnknownSymbolException if the text of any
            // the annotation symbols cannot be resolved.
            throw _constructReadException(e.getMessage(), e);
        }
    }

    @Override
    public JsonParser skipChildren() throws JacksonException
    {
       if (_currToken != JsonToken.START_OBJECT
            && _currToken != JsonToken.START_ARRAY) {
            return this;
        }
        int open = 1;

        // Since proper matching of start/end markers is handled
        // by nextToken(), we'll just count nesting levels here
        while (true) {
            JsonToken t = nextToken();
            if (t == null) {
                _handleEOF(); // won't return in this case...
                return this;
            }
            switch (t) {
            case START_OBJECT:
            case START_ARRAY:
                ++open;
                break;
            case END_OBJECT:
            case END_ARRAY:
                if (--open == 0) {
                    return this;
                }
                break;
            default:
            }
        }
    }

    /*
    /**********************************************************************
    /* Internal helper methods
    /**********************************************************************
      */

    protected JsonToken _tokenFromType(IonType type)
    {
        // One twist: Ion exposes nulls as typed ones... so:
        if (_reader.isNullValue()) {
            return JsonToken.VALUE_NULL;
        }

        switch (type) {
        case BOOL:
            return _reader.booleanValue() ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE;
        case DECIMAL:
        case FLOAT:
            return JsonToken.VALUE_NUMBER_FLOAT;
        case INT:
            return JsonToken.VALUE_NUMBER_INT;
        case STRING:
        case SYMBOL:
            return JsonToken.VALUE_STRING;
            /* This is bit trickier: Ion has precise understanding of what it is... but
             * to retain that knowledge, let's consider it an embedded object for now
             */
        case NULL: // I guess this must then be "untyped" null?
            return JsonToken.VALUE_NULL;
        case LIST:
        case SEXP:
            return JsonToken.START_ARRAY;
        case STRUCT:
            return JsonToken.START_OBJECT;
        case TIMESTAMP:
            return JsonToken.VALUE_EMBEDDED_OBJECT;
        default:
        }
        // and actually everything also as sort of alien thing...
        // (BLOB, CLOB)
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * Method called when an EOF is encountered between tokens.
     */
    @Override
    protected void _handleEOF() throws StreamReadException
    {
        if (!_streamReadContext.inRoot()) {
            _reportError(": expected close marker for "+_streamReadContext.typeDesc()+" (from "
                    +_streamReadContext.startLocation(_ioContext.contentReference())+")");
        }
    }

    /**
     * Checks whether given failure -- typically {@code IonException} from ion-java --
     * wraps a {@link StreamConstraintsException} thrown from the source being read, and
     * if so rethrows it as-is. Constraint violations are detected while {@code IonReader}
     * pulls from the source, and ion-java may wrap what we throw; without this they
     * would surface as corrupt-content errors [dataformats-binary#805].
     */
    static void _rethrowIfConstraintViolation(Throwable e) throws StreamConstraintsException
    {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof StreamConstraintsException) {
                throw (StreamConstraintsException) t;
            }
        }
    }

    private <T> T _reportCorruptContent(Throwable e) throws StreamReadException
    {
        _rethrowIfConstraintViolation(e);
        String origMsg = e.getMessage();
        if (origMsg == null) {
            origMsg = "[no exception message]";
        }
        final String msg = String.format("Corrupt content to decode; underlying `IonReader` problem: (%s) %s",
                e.getClass().getName(), origMsg);
        throw _constructReadException(msg, e);
    }

    private <T> T _reportCorruptNumber(Throwable e) throws StreamReadException
    {
        _rethrowIfConstraintViolation(e);
        String origMsg = e.getMessage();
        if (origMsg == null) {
            origMsg = "[no exception message]";
        }
        final String msg = String.format("Corrupt Number value to decode; underlying `IonReader` problem: (%s) %s",
                e.getClass().getName(), origMsg);
        throw _constructReadException(msg, e);
    }
}
