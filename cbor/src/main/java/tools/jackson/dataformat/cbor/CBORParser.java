package tools.jackson.dataformat.cbor;

import static tools.jackson.dataformat.cbor.CBORConstants.*;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;

import tools.jackson.core.*;
import tools.jackson.core.base.ParserBase;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.io.NumberInput;
import tools.jackson.core.json.DupDetector;
import tools.jackson.core.sym.ByteQuadsCanonicalizer;
import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.ByteArrayBuilder;
import tools.jackson.core.util.ByteArrayUtil;
import tools.jackson.core.util.JacksonFeatureSet;

public class CBORParser extends ParserBase
{
    /**
     * Class for keeping track of tags in an optimized manner.
     */
    public static final class TagList
    {
        public TagList() {
            _tags = new int[8];
            _tagCount = 0;
        }

        /**
         * Gets the number of tags available.
         *
         * @return The number of tags.
         */
        public int size() {
            return _tagCount;
        }

        /**
         * Checks whether the tag list is empty.
         *
         * @return {@code true} if there are no tags, {@code false} if there are tags..
         */
        public boolean isEmpty() {
            return _tagCount == 0;
        }

        /**
         * Clears the tags from the list.
         */
        public void clear() {
            _tagCount = 0;
        }

        /**
         * Adds a tag to the list.
         *
         * @param tag The tag to add.
         */
        public void add(int tag) {
            if (_tagCount == _tags.length) {
                // Geometric growth: linear growth would make a long run of
                // tags (which CBOR allows) quadratic to accumulate
                _tags = Arrays.copyOf(_tags, _tagCount + Math.max(8, _tagCount >> 1));
            }

            _tags[_tagCount++] = tag;
        }

        /**
         * Checks if a tag is present.
         *
         * @param tag The tag to check.
         * @return {@code true} if the tag is present, {@code false} if it is not.
         */
        public boolean contains(int tag) {
            for (int i = 0; i < _tagCount; ++i) {
                if (_tags[i] == tag) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Gets the first tag in the list. This is primarily to support the legacy API.
         *
         * @return The first tag or -1 if there are no tags.
         */
        public int getFirstTag() {
            if (_tagCount == 0) {
                return -1;
            }
            return _tags[0];
        }

        private int[] _tags;
        private int _tagCount;
    }

    private final static Charset UTF8 = StandardCharsets.UTF_8;

    private final static int[] UTF8_UNIT_CODES = CBORConstants.sUtf8UnitLengths;

    // @since 2.20
    private final static BigInteger BI_MINUS_ONE = BigInteger.ONE.negate();

    // Constants for handling of 16-bit "mini-floats"
    private final static double MATH_POW_2_10 = Math.pow(2, 10);
    private final static double MATH_POW_2_NEG14 = Math.pow(2, -14);

    // [dataformats-binary#186] Avoid OOME/DoS for bigger binary;
    //  read only up to 250k
    protected final static int LONGEST_NON_CHUNKED_BINARY = 250_000;

    // @since 2.14 - require some overrides
    protected final static JacksonFeatureSet<StreamReadCapability> CBOR_READ_CAPABILITIES =
            DEFAULT_READ_CAPABILITIES.with(StreamReadCapability.EXACT_FLOATS);

    /**
     * Whether VarHandles are usable on this runtime; probed once at class load.
     * Being {@code static final} lets the branches in {@link #_decode32Bits()},
     * {@link #_decode64Bits()} and {@link #_decodeQuad} fold away at JIT time.
     *
     * @since 3.3
     */
    private final static boolean _VARHANDLE_AVAILABLE = _checkVarHandleAvailable();

    private static boolean _checkVarHandleAvailable() {
        // NOTE: this call is what first loads `CBORVarHandleUtil`, and that class
        // names `VarHandle` in its field/method signatures. On a runtime lacking
        // `java.lang.invoke.VarHandle` (some Android builds) loading it raises
        // `NoClassDefFoundError` -- an Error, not an Exception -- so `Throwable`
        // is what has to be caught here. Without this guard the failure would
        // propagate out of this class's initializer and make the parser unusable.
        try {
            return CBORVarHandleUtil.isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /*
    /**********************************************************************
    /* Configuration
    /**********************************************************************
     */

    /**
     * Bit flag composed of bits that indicate which
     * {@link CBORReadFeature}s are enabled.
     */
    protected final int _formatFeatures;

    /*
    /**********************************************************************
    /* Parsing state
    /**********************************************************************
     */

    /**
     * Information about parser context, context in which
     * the next token is to be parsed (root, array, object).
     */
    protected CBORReadContext _streamReadContext;

    /**
     * Helper variables used when dealing with chunked content.
     */
    private int _chunkLeft, _chunkEnd;

    /**
     * We will keep track of tag values for possible future use.
     */
    protected TagList _tagValues = new TagList();

    /**
     * When major type 7 value is encountered and exposed as {@link JsonToken#VALUE_EMBEDDED_OBJECT},
     * the value will be stored here.
     *
     * @since 2.20
     */
    protected CBORSimpleValue _simpleValue;
    
    /**
     * Flag that indicates that the current token has not yet
     * been fully processed, and needs to be finished for
     * some access (or skipped to obtain the next token)
     */
    protected boolean _tokenIncomplete = false;

    /**
     * Type byte of the current token
     */
    protected int _typeByte;

    /**
     * Type to keep track of a list of string references. A depth is stored to know when to pop the
     * references off the stack for nested namespaces.
     */
    protected static final class StringRefList
    {
        public StringRefList(int depth) {
            this.depth = depth;
        }

        public ArrayList<Object> stringRefs = new ArrayList<>();
        public int depth;
    }

    /**
     * Type to keep a stack of string refs based on namespaces within the document.
     */
    protected static final class StringRefListStack {
        public void push(boolean hasNamespace) {
            if (hasNamespace) {
                _stringRefs.push(new StringRefList(_nestedDepth));
            }
            ++_nestedDepth;
        }

        public void pop() {
            --_nestedDepth;
            if (!_stringRefs.isEmpty() && _stringRefs.peek().depth == _nestedDepth) {
                _stringRefs.pop();
            }
        }

        public StringRefList peek() {
            return _stringRefs.peek();
        }

        public boolean empty() {
            return _stringRefs.isEmpty();
        }

        // 28-Jul-2026, tatu: [dataformats-binary#742] Use non-synchronized
        //   `ArrayDeque` instead of (synchronized) `Stack`
        private final ArrayDeque<StringRefList> _stringRefs = new ArrayDeque<>();
        private int _nestedDepth = 0;
    }

    /**
     * Stack of text and binary string references.
     */
    protected StringRefListStack _stringRefs = new StringRefListStack();

    /**
     * Shared string that should be used in place of _textBuffer when a string reference is used.
     */
    protected String _sharedString;

    /*
    /**********************************************************************
    /* Input source config, state
    /**********************************************************************
     */

    /**
     * Input stream that can be used for reading more content, if one
     * in use. May be null, if input comes just as a full buffer,
     * or if the stream has been closed.
     */
    protected InputStream _inputStream;

    /**
     * Current buffer from which data is read; generally data is read into
     * buffer from input source, but in some cases pre-loaded buffer
     * is handed to the parser.
     */
    protected byte[] _inputBuffer;

    /**
     * Flag that indicates whether the input buffer is recyclable (and
     * needs to be returned to recycler once we are done) or not.
     * <p>
     * If it is not, it also means that parser can NOT modify underlying
     * buffer.
     */
    protected boolean _bufferRecyclable;

    /*
    /**********************************************************************
    /* Symbol handling, decoding
    /**********************************************************************
     */

    /**
     * Symbol table that contains field names encountered so far
     */
    protected final ByteQuadsCanonicalizer _symbols;

    /**
     * Temporary buffer used for name parsing.
     */
    protected int[] _quadBuffer = NO_INTS;

    /**
     * Quads used for hash calculation
     */
    protected int _quad1, _quad2, _quad3;

    /**
     * Marker flag to indicate that standard symbol handling is used
     * (one with symbol table assisted canonicalization. May be disabled
     * in which case alternate stream-line, non-canonicalizing handling
     * is used: usually due to set of symbols
     * (Object property names) is unbounded and will not benefit from
     * canonicalization attempts.
     */
    protected final boolean _symbolsCanonical;

    /*
    /**********************************************************************
    /* Life-cycle
    /**********************************************************************
     */

    public CBORParser(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int cborFeatures,
            ByteQuadsCanonicalizer sym,
            InputStream in, byte[] inputBuffer, int start, int end,
            boolean bufferRecyclable)
    {
        super(readCtxt, ioCtxt, parserFeatures);
        _formatFeatures = cborFeatures;
        _symbols = sym;
        _symbolsCanonical = sym.isCanonicalizing();

        _inputStream = in;
        _inputBuffer = inputBuffer;
        _inputPtr = start;
        _inputEnd = end;
        _bufferRecyclable = bufferRecyclable;
        DupDetector dups = StreamReadFeature.STRICT_DUPLICATE_DETECTION.enabledIn(parserFeatures)
                ? DupDetector.rootDetector(this) : null;
        _streamReadContext = CBORReadContext.createRootContext(dups);

        _tokenInputRow = -1;
        _tokenInputCol = -1;
    }

    /*
    /**********************************************************************
    /* Versioned
    /**********************************************************************
     */

    @Override
    public Version version() {
        return PackageVersion.VERSION;
    }

    /*
    /**********************************************************************
    /* Configuration
    /**********************************************************************
     */

    @Override
    public JacksonFeatureSet<StreamReadCapability> streamReadCapabilities() {
        return CBOR_READ_CAPABILITIES;
    }

    // @since 3.2
    @Override
    public boolean willInternPropertyNames() {
        return _symbols.willInternStrings();
    }

    /*
    /**********************************************************************
    /* Extended API
    /**********************************************************************
     */

    /**
     * Method that can be used to access tag id associated with
     * the most recently decoded value (whether completely, for
     * scalar values, or partially, for Objects/Arrays), if any.
     * If no tag was associated with it, -1 is returned.
     *<p>
     * NOTE: tag ids are unsigned, so ones above {@link Integer#MAX_VALUE}
     * (up to {@code 2^32 - 2}) are returned as negative values: only -1
     * means "no tag".
     */
    public int getCurrentTag() {
        return _tagValues.getFirstTag();
    }

    /**
     * Method that can be used to access all tag ids associated with
     * the most recently decoded value (whether completely, for
     * scalar values, or partially, for Objects/Arrays), if any.
     *<p>
     * NOTE: as with {@link #getCurrentTag()}, tag ids above
     * {@link Integer#MAX_VALUE} are included as negative values.
     *
     * @since 2.15
     */
    public TagList getCurrentTags() {
        return _tagValues;
    }

    /*
    /**********************************************************************
    /* Abstract impls
    /**********************************************************************
     */

    @Override public TokenStreamContext streamReadContext() { return _streamReadContext; }
    @Override public void assignCurrentValue(Object v) { _streamReadContext.assignCurrentValue(v); }
    @Override public Object currentValue() { return _streamReadContext.currentValue(); }

    @Override
    public int releaseBuffered(OutputStream out)
    {
        int count = _inputEnd - _inputPtr;
        if (count < 1) {
            return 0;
        }
        // let's just advance ptr to end
        int origPtr = _inputPtr;
        try {
            out.write(_inputBuffer, origPtr, count);
        } catch (IOException e) {
            throw _wrapIOFailure(e);
        }
        return count;
    }

    @Override
    public Object streamReadInputSource() {
        return _inputStream;
    }

    /**
     * Overridden since we do not really have character-based locations,
     * but we do have byte offset to specify.
     */
    @Override
    public TokenStreamLocation currentTokenLocation()
    {
        // token location is correctly managed...
        return new TokenStreamLocation(_ioContext.contentReference(),
                _tokenInputTotal, // bytes
                -1, -1, (int) _tokenInputTotal); // char offset, line, column
    }

    /**
     * Overridden since we do not really have character-based locations,
     * but we do have byte offset to specify.
     */
    @Override
    public TokenStreamLocation currentLocation()
    {
        final long offset = _currInputProcessed + _inputPtr;
        return new TokenStreamLocation(_ioContext.contentReference(),
                offset, // bytes
                -1, -1, (int) offset); // char offset, line, column
    }

    /**
     * Method that can be called to get the name associated with
     * the current event.
     */
    @Override
    public String currentName()
    {
        if (_currToken == JsonToken.START_OBJECT || _currToken == JsonToken.START_ARRAY) {
            return _streamReadContext.getParent().currentName();
        }
        return _streamReadContext.currentName();
    }

    /*
    /**********************************************************************
    /* Abstract methods/overrides, closing parser
    /**********************************************************************
     */

    /**
     * Method called to release internal buffers owned by the base
     * reader. This may be called along with {@link #_closeInput} (for
     * example, when explicitly closing this reader instance), or
     * separately (if need be).
     */
    @Override
    protected void _releaseBuffers()
    {
        super._releaseBuffers();
        _symbols.release();
        if (_bufferRecyclable) {
            byte[] buf = _inputBuffer;
            if (buf != null) {
                _inputBuffer = null;
                _ioContext.releaseReadIOBuffer(buf);
            }
        }
    }

    @Override
    protected void _closeInput() {
        if (_inputStream != null) {
            if (_ioContext.isResourceManaged() || isEnabled(StreamReadFeature.AUTO_CLOSE_SOURCE)) {
                try {
                    _inputStream.close();
                } catch (IOException e) {
                    throw _wrapIOFailure(e);
                }
            }
            _inputStream = null;
        }
    }

    /*
    /**********************************************************************
    /* Overridden methods, other
    /**********************************************************************
     */

    @Override
    public boolean hasStringCharacters()
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            // yes; is or can be made available efficiently as char[]
            return _sharedString != null || _textBuffer.hasTextAsCharacters();
        }
        // other types, no benefit from accessing as char[]
        return false;
    }

    /*
    /**********************************************************************
    /* JsonParser impl
    /**********************************************************************
     */

    @Override
    public JsonToken nextToken() throws JacksonException
    {
        // For longer tokens (text, binary), we'll only read when requested
        if (_tokenIncomplete) {
            _skipIncomplete();
        }
        _tokenInputTotal = _currInputProcessed + _inputPtr;

        // also: clear any data retained for previous token
        _clearRetainedValues();

        // First: need to keep track of lengths of defined-length Arrays and
        // Objects (to materialize END_ARRAY/END_OBJECT as necessary);
        // as well as handle names for Object entries.
        if (_streamReadContext.inObject()) {
            if (_currToken != JsonToken.PROPERTY_NAME) {
                _tagValues.clear();
                // completed the whole Object?
                if (!_streamReadContext.expectMoreValues()) {
                    _closeScope();
                    return _updateToken(JsonToken.END_OBJECT);
                }
                return _updateToken(_decodePropertyName());
            }
        } else {
            if (!_streamReadContext.expectMoreValues()) {
                _tagValues.clear();
                _closeScope();
                return _updateToken(JsonToken.END_ARRAY);
            }
        }
        if (_inputPtr >= _inputEnd) {
            if (!loadMore()) {
                return _eofAsNextToken();
            }
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        int type = (ch >> 5);
        int lowBits = ch & 0x1F;

        // One special case: need to consider tag as prefix first:
        _tagValues.clear();
        while (type == 6) {
            _tagValues.add(_decodeTag(lowBits));
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    return _eofAsNextToken();
                }
            }
            ch = _inputBuffer[_inputPtr++] & 0xFF;
            type = (ch >> 5);
            lowBits = ch & 0x1F;
        }

        boolean stringrefNamespace = _tagValues.contains(TAG_ID_STRINGREF_NAMESPACE);

        switch (type) {
        case 0: // positive int
            _numTypesValid = NR_INT;
            if (lowBits <= 23) {
                _numberInt = lowBits;
            } else {
                switch (lowBits - 24) {
                case 0:
                    _numberInt = _decode8Bits();
                    break;
                case 1:
                    _numberInt = _decode16Bits();
                    break;
                case 2:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        int v = _decode32Bits();
                        if (v >= 0) {
                            _numberInt = v;
                        } else {
                            long l = (long) v;
                            _numberLong = l & 0xFFFFFFFFL;
                            _numTypesValid = NR_LONG;
                        }
                    }
                    break;
                case 3:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        long l = _decode64Bits();
                        if (l >= 0L) {
                            _numberLong = l;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberBigInt = _bigPositive(l);
                            _numTypesValid = NR_BIGINT;
                        }
                    }
                    break;
                default:
                    _invalidToken(ch);
                }
            }
            if (!_tagValues.isEmpty()) {
                return _handleTaggedInt(_tagValues);
            }
            return _updateToken(JsonToken.VALUE_NUMBER_INT);
        case 1: // negative int
            _numTypesValid = NR_INT;
            if (lowBits <= 23) {
                _numberInt = -lowBits - 1;
            } else {
                switch (lowBits - 24) {
                case 0:
                    _numberInt = -_decode8Bits() - 1;
                    break;
                case 1:
                    _numberInt = -_decode16Bits() - 1;
                    break;
                case 2:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        int v = _decode32Bits();
                        if (v < 0) {
                            long unsignedBase = (long) v & 0xFFFFFFFFL;
                            _numberLong = -unsignedBase - 1L;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberInt = -v - 1;
                        }
                    }
                    break;
                case 3:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        long l = _decode64Bits();
                        if (l >= 0L) {
                            _numberLong = -l - 1L;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberBigInt = _bigNegative(l);
                            _numTypesValid = NR_BIGINT;
                        }
                    }
                    break;
                default:
                    _invalidToken(ch);
                }
            }
            return _updateToken(JsonToken.VALUE_NUMBER_INT);

        case 2: // byte[]
            _typeByte = ch;
            _tokenIncomplete = true;
            if (!_tagValues.isEmpty()) {
                return _handleTaggedBinary(_tagValues);
            }
            return _updateToken(JsonToken.VALUE_EMBEDDED_OBJECT);

        case 3: // String
            _typeByte = ch;
            _tokenIncomplete = true;
            return _updateToken(JsonToken.VALUE_STRING);

        case 4: // Array
            _stringRefs.push(stringrefNamespace);
            {
                int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_ARRAY, lowBits);
                if (!_tagValues.isEmpty()) {
                    return _handleTaggedArray(_tagValues, len);
                }
                createChildArrayContext(len);
            }
            return _updateToken(JsonToken.START_ARRAY);

        case 5: // Object
            _stringRefs.push(stringrefNamespace);
            _updateToken(JsonToken.START_OBJECT);
            {
                int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_OBJECT, lowBits);
                createChildObjectContext(len);
            }
            return _currToken;

        case 7:
        default: // misc: tokens, floats
            switch (lowBits) {
            case 20:
                return _updateToken(JsonToken.VALUE_FALSE);
            case 21:
                return _updateToken(JsonToken.VALUE_TRUE);
            case 22:
                return _updateToken(JsonToken.VALUE_NULL);
            case 23:
                return _updateToken(_decodeUndefinedValue());

            case 25: // 16-bit float...
                // As per [http://stackoverflow.com/questions/5678432/decompressing-half-precision-floats-in-javascript]
                {
                    _numberFloat = (float) _decodeHalfSizeFloat();
                    _numTypesValid = NR_FLOAT;
                }
                return _updateToken(JsonToken.VALUE_NUMBER_FLOAT);
            case 26: // Float32
                {
                    _numberFloat = Float.intBitsToFloat(_decode32Bits());
                    _numTypesValid = NR_FLOAT;
                }
                return _updateToken(JsonToken.VALUE_NUMBER_FLOAT);
            case 27: // Float64
                _numberDouble = Double.longBitsToDouble(_decode64Bits());
                _numTypesValid = NR_DOUBLE;
                return _updateToken(JsonToken.VALUE_NUMBER_FLOAT);
            case 31: // Break
                if (_streamReadContext.inArray()) {
                    if (!_streamReadContext.hasExpectedLength()) {
                        _closeScope();
                        return _updateToken(JsonToken.END_ARRAY);
                    }
                }
                // Object end-marker can't occur here
                _reportUnexpectedBreak();
            }
            return _updateToken(_decodeSimpleValue(lowBits, ch));
        }
    }

    protected String _numberToName(int ch, boolean neg, TagList tags) throws JacksonException
    {
        boolean isStringref = tags.contains(TAG_ID_STRINGREF);
        final int lowBits = ch & 0x1F;
        int i;
        if (lowBits <= 23) {
            i = lowBits;
        } else {
            switch (lowBits) {
            case 24:
                i = _decode8Bits();
                break;
            case 25:
                i = _decode16Bits();
                break;
            case 26:
                i = _decode32Bits();
                // [dataformats-binary#269] (and earlier [dataformats-binary#30]),
                // got some edge case to consider
                if (i < 0) {
                    if (isStringref) {
                        _reportError("String reference index too large");
                    }
                    long l;
                    if (neg) {
                        long unsignedBase = (long) i & 0xFFFFFFFFL;
                        l = -unsignedBase - 1L;
                    } else {
                        l = (long) i;
                        l = l & 0xFFFFFFFFL;
                    }
                    return String.valueOf(l);
                }
                break;
            case 27:
                {
                    if (isStringref) {
                        _reportError("String reference index too large");
                    }
                    long l = _decode64Bits();
                    if (neg) {
                        l = -l - 1L;
                    }
                    return String.valueOf(l);
                }
            default:
                throw _constructReadException("Invalid length indicator for ints (%d), token 0x%s",
                        lowBits, Integer.toHexString(ch));
            }
        }
        if (neg) {
            i = -i - 1;
        }

        if (isStringref) {
            if (_stringRefs.empty()) {
                _reportError("String reference outside of a namespace");
            }

            StringRefList stringRefs = _stringRefs.peek();
            if (i < 0 || i >= stringRefs.stringRefs.size()) {
                _reportError("String reference (" + i + ") out of range");
            }

            Object str = stringRefs.stringRefs.get(i);
            if (str instanceof String s) {
                return s;
            }
            return new String((byte[]) str, UTF8);
        }
        return String.valueOf(i);
    }

    protected JsonToken _handleTaggedInt(TagList tags) throws JacksonException {
        // For now all we should get is stringref
        if (!tags.contains(TAG_ID_STRINGREF)) {
            return _updateToken(JsonToken.VALUE_NUMBER_INT);
        }

        if (_stringRefs.empty()) {
            _reportError("String reference outside of a namespace");
        } else if (_numTypesValid != NR_INT) {
            _reportError("String reference index too large");
        }

        StringRefList stringRefs = _stringRefs.peek();

        if (_numberInt < 0 || _numberInt >= stringRefs.stringRefs.size()) {
            _reportError("String reference (" + _numberInt + ") out of range");
        }

        Object str = stringRefs.stringRefs.get(_numberInt);
        if (str instanceof String s) {
            _sharedString = s;
            return _updateToken(JsonToken.VALUE_STRING);
        }
        _binaryValue = (byte[]) str;
        return _handleTaggedBinary(tags);
    }

    protected JsonToken _handleTaggedBinary(TagList tags) throws JacksonException
    {
        // For now all we should get is BigInteger
        boolean neg;
        if (tags.contains(TAG_BIGNUM_POS)) {
            neg = false;
        } else if (tags.contains(TAG_BIGNUM_NEG)) {
            neg = true;
        } else {
            // 12-May-2016, tatu: Since that's all we know, let's otherwise
            //   just return default Binary data marker
            // 16-Jan-2024, tatu: Esoteric edge case where we have marked
            //   `int` as being tokenized
            _numTypesValid = NR_UNKNOWN;
            return _updateToken(JsonToken.VALUE_EMBEDDED_OBJECT);
        }

        // First: get the data
        if (_tokenIncomplete) {
            _finishToken();
        }

        // [dataformats-binar#261]: handle this special case
        if (_binaryValue.length == 0) {
            _numberBigInt = BigInteger.ZERO;
        } else {
            _streamReadConstraints.validateIntegerLength(_binaryValue.length);
            final BigInteger nr;
            if (neg) {
                if (CBORReadFeature.DECODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING.enabledIn(_formatFeatures)) {
                    nr = BI_MINUS_ONE.subtract(new BigInteger(1, _binaryValue));
                } else {
                    nr = new BigInteger(_binaryValue).negate();
                }
            } else {
                // Bignum content is unsigned magnitude, so must not decode as
                // two's complement (high bit set would otherwise yield negative value)
                nr = new BigInteger(1, _binaryValue);
            }
            _numberBigInt = nr;
        }
        _numTypesValid = NR_BIGINT;
        _tagValues.clear();
        return _updateToken(JsonToken.VALUE_NUMBER_INT);
    }

    protected JsonToken _handleTaggedArray(TagList tags, int len) throws JacksonException
    {
        // For simplicity, let's create matching array context -- in perfect
        // world that wouldn't be necessarily, but in this one there are
        // some constraints that make it necessary
        createChildArrayContext(len);

        // BigDecimal is the only thing we know for sure
        if (!tags.contains(CBORConstants.TAG_DECIMAL_FRACTION)) {
            return _updateToken(JsonToken.START_ARRAY);
        }
        _updateToken(JsonToken.START_ARRAY);

        // but has to have length of 2; otherwise we have a problem...
        if (len != 2) {
            _reportError("Unexpected array size ("+len+") for tagged 'decimal fraction' value; should have exactly 2 number elements");
        }
        // and then use recursion to get values
        // First: exponent, which MUST be a simple integer value
        if (!_checkNextIsIntInArray("decimal fraction")) {
            _reportError("Unexpected token ("+currentToken()+") as the first part of 'decimal fraction' value: should get VALUE_NUMBER_INT");
        }
        // 27-Nov-2019, tatu: As per [dataformats-binary#139] need to change sign here
        final int exp;
        if ((_numTypesValid == NR_INT) && (_numberInt != Integer.MIN_VALUE)) {
            exp = -_numberInt;
        } else {
            exp = _decimalFractionScale();
        }

        // Should get an integer value; int/long/BigInteger
        if (!_checkNextIsIntInArray("decimal fraction")) {
            _reportError("Unexpected token ("+currentToken()+") as the second part of 'decimal fraction' value: should get VALUE_NUMBER_INT");
        }

        // important: check number type here
        BigDecimal dec;
        NumberType numberType = getNumberType();
        if (numberType == NumberType.BIG_INTEGER) {
            dec = new BigDecimal(getBigIntegerValue(), exp);
        } else  {
            dec = BigDecimal.valueOf(getLongValue(), exp);
        }

        // but verify closing END_ARRAY here, as this will now override current token
        if (!_checkNextIsEndArray()) {
            _reportError("Unexpected token ("+currentToken()+") after 2 elements of 'decimal fraction' value");
        }

        // which needs to be reset here
        _numberBigDecimal = dec;
        _numTypesValid = NR_BIGDECIMAL;
        return _updateToken(JsonToken.VALUE_NUMBER_FLOAT);
    }

    // [dataformats-binary#842]: exponent of 2^31 is valid (scale of Integer.MIN_VALUE),
    // but -2^31 is not (would need scale of 2^31), so need to negate as long
    // @since 3.1.8
    private int _decimalFractionScale() throws JacksonException
    {
        final long exp64;
        if (getNumberType() == NumberType.BIG_INTEGER) {
            final BigInteger big = getBigIntegerValue();
            if (big.bitLength() > 63) {
                _reportDecimalFractionExponentOutOfRange(big);
            }
            exp64 = big.longValue();
        } else {
            exp64 = getLongValue();
        }
        final long scale64 = -exp64;
        if ((scale64 < Integer.MIN_VALUE) || (scale64 > Integer.MAX_VALUE)) {
            _reportDecimalFractionExponentOutOfRange(exp64);
        }
        return (int) scale64;
    }

    // @since 3.1.8
    private void _reportDecimalFractionExponentOutOfRange(Object exp) throws JacksonException
    {
        _reportError("Exponent ("+exp+") of 'decimal fraction' value out of range for `BigDecimal`: must be within ["
                +(-(long) Integer.MAX_VALUE)+", "+(-(long) Integer.MIN_VALUE)+"]");
    }

    /**
     * Heavily simplified method that does a subset of what {@code nextToken()} does to basically
     * only (1) determine that we are getting {@code JsonToken.VALUE_NUMBER_INT} (if not,
     * return with no processing) and (2) if so, prepare state so that number accessor
     * method will work).
     * <p>
     * Note that in particular this method DOES NOT reset state that {@code nextToken()} would do,
     * but will change current token type to allow access.
     */
    protected final boolean _checkNextIsIntInArray(final String typeDesc) throws JacksonException
    {
        // We know we are in array, with length prefix so:
        if (!_streamReadContext.expectMoreValues()) {
            _tagValues.clear();
            _closeScope();
            _updateToken(JsonToken.END_ARRAY);
            return false;
        }

        if (_inputPtr >= _inputEnd) {
            if (!loadMore()) {
                _eofAsNextToken();
                return false;
            }
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        int type = (ch >> 5);
        int lowBits = ch & 0x1F;

        // 01-Nov-2019, tatu: We may actually need tag so decode it, but do not assign
        //   (that'd override tag we already have)
        TagList tagValues = null;
        while (type == 6) {
            if (tagValues == null) {
                tagValues = new TagList();
            }
            tagValues.add(_decodeTag(lowBits));
            if ((_inputPtr >= _inputEnd) && !loadMore()) {
                _eofAsNextToken();
                return false;
            }
            ch = _inputBuffer[_inputPtr++] & 0xFF;
            type = (ch >> 5);
            lowBits = ch & 0x1F;
        }

        switch (type) {
        case 0: // positive int
            _numTypesValid = NR_INT;
            if (lowBits <= 23) {
                _numberInt = lowBits;
            } else {
                switch (lowBits - 24) {
                case 0:
                    _numberInt = _decode8Bits();
                    break;
                case 1:
                    _numberInt = _decode16Bits();
                    break;
                case 2:
                    {
                        int v = _decode32Bits();
                        if (v >= 0) {
                            _numberInt = v;
                        } else {
                            long l = (long) v;
                            _numberLong = l & 0xFFFFFFFFL;
                            _numTypesValid = NR_LONG;
                        }
                    }
                    break;
                case 3:
                    {
                        long l = _decode64Bits();
                        if (l >= 0L) {
                            _numberLong = l;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberBigInt = _bigPositive(l);
                            _numTypesValid = NR_BIGINT;
                        }
                    }
                    break;
                default:
                    _invalidToken(ch);
                }
            }
            if (tagValues == null) {
                _updateToken(JsonToken.VALUE_NUMBER_INT);
                return true;
            }
            // [dataformats-binary#842]: tagged int may resolve to something else
            // (like String for stringref), so need to verify
            return (_handleTaggedInt(tagValues) == JsonToken.VALUE_NUMBER_INT);
        case 1: // negative int
            _numTypesValid = NR_INT;
            if (lowBits <= 23) {
                _numberInt = -lowBits - 1;
            } else {
                switch (lowBits - 24) {
                case 0:
                    _numberInt = -_decode8Bits() - 1;
                    break;
                case 1:
                    _numberInt = -_decode16Bits() - 1;
                    break;
                case 2:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        int v = _decode32Bits();
                        if (v < 0) {
                            long unsignedBase = (long) v & 0xFFFFFFFFL;
                            _numberLong = -unsignedBase - 1L;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberInt = -v - 1;
                        }
                    }
                    break;
                case 3:
                    // 15-Oct-2016, as per [dataformats-binary#30], we got an edge case here
                    {
                        long l = _decode64Bits();
                        if (l >= 0L) {
                            _numberLong = -l - 1L;
                            _numTypesValid = NR_LONG;
                        } else {
                            _numberBigInt = _bigNegative(l);
                            _numTypesValid = NR_BIGINT;
                        }
                    }
                    break;
                default:
                    _invalidToken(ch);
                }
            }
            _updateToken(JsonToken.VALUE_NUMBER_INT);
            return true;

        case 2: // byte[]
            // ... but we only really care about very specific case of `BigInteger`
            if (tagValues == null) {
                break;
            }
            _typeByte = ch;
            _tokenIncomplete = true;
            _updateToken(_handleTaggedBinary(tagValues));
            return (_currToken == JsonToken.VALUE_NUMBER_INT);
        }

        // Important! Need to push back the last byte read (but not consumed)
        --_inputPtr;
        // and now it is safe to decode next token, too
        nextToken();
        return false;
    }

    protected final boolean _checkNextIsEndArray() throws JacksonException
    {
        // We know we are in array, with length prefix, and this is where we should be:
        if (!_streamReadContext.expectMoreValues()) {
            _tagValues.clear();
            _closeScope();
            _updateToken(JsonToken.END_ARRAY);
            return true;
        }

        // But while we otherwise could bail out we should check what follows for better
        // error reporting... yet we ALSO must avoid direct call to `nextToken()` to avoid
        // [dataformats-binary#185]
        int ch = _inputBuffer[_inputPtr++];
        int type = (ch >> 5) & 0x7;

        // No use for tag but removing it is necessary
        while (type == 6) {
            if ((_inputPtr >= _inputEnd) && !loadMore()) {
                _eofAsNextToken();
                return false;
            }
            ch = _inputBuffer[_inputPtr++];
            type = (ch >> 5) & 0x7;
        }
        // and that's what we need to do for safety; now can drop to generic handling:

        // Important! Need to push back the last byte read (but not consumed)
        --_inputPtr;
        return nextToken() == JsonToken.END_ARRAY; // should never match
    }

    // base impl is fine:
    //public String currentName() throws JacksonException

    /**
     * Method for forcing full read of current token, even if it might otherwise
     * only be read if data is accessed via {@link #getString()} and similar methods.
     */
    @Override
    public void finishToken() throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
    }

    /*
    /**********************************************************
    /* Public API, traversal, optimized: nextName
    /**********************************************************
     */

    @Override
    public boolean nextName(SerializableString str) throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting field name, so handle that first:
        if (_streamReadContext.inObject() && _currToken != JsonToken.PROPERTY_NAME) {
            if (_tokenIncomplete) {
                _skipIncomplete();
            }
            _tokenInputTotal = _currInputProcessed + _inputPtr;
            // need to clear retained values for previous token
            _clearRetainedValues();
            _tagValues.clear();
            // completed the whole Object?
            if (!_streamReadContext.expectMoreValues()) {
                _closeScope();
                _updateToken(JsonToken.END_OBJECT);
                return false;
            }
            // Must compare raw UTF-8 bytes: CBOR has no escaping, so JSON-quoted
            // bytes (`asQuotedUTF8()`) would falsely match a name containing the
            // escaped form (like `a\"b` for `a"b`)
            byte[] nameBytes = str.asUnquotedUTF8();
            final int byteLen = nameBytes.length;
            // NOTE: [dataformats-binary#725] `maxNameLength` deliberately NOT
            //   enforced by the fast path below: length matched is that of the
            //   name caller asked for, so it is not attacker-controlled (and is
            //   at most 255 bytes, at that). Names that do not match, or that
            //   are not fully buffered, are decoded by `_decodePropertyName()`,
            //   which does enforce the limit
            // fine; require room for up to 2-byte marker, data itself
            int ptr = _inputPtr;
            if ((ptr + byteLen + 1) < _inputEnd) {
                final int ch = _inputBuffer[ptr++];
                // only handle usual textual type
                if (((ch >> 5) & 0x7) == MAJOR_TYPE_TEXT) {
                    int lenMarker = ch & 0x1F;
                    if (lenMarker <= 24) {
                        // 24-Jul-2026, tatu: [dataformats-binary#727] Marker 24 (not 23!)
                        //    is the one that indicates 1-byte length suffix; values
                        //    0x00 - 0x17 (0 - 23) are lengths as-is
                        if (lenMarker == 24) {
                            lenMarker = _inputBuffer[ptr++] & 0xFF;
                        }
                        if (lenMarker == byteLen) {
                            int i = 0;
                            while (true) {
                                if (i == lenMarker) {
                                    _inputPtr = ptr + i;
                                    String strValue = str.getValue();
                                    if (!_stringRefs.empty() &&
                                            shouldReferenceString(_stringRefs.peek().stringRefs.size(),
                                                    byteLen)) {
                                        _stringRefs.peek().stringRefs.add(strValue);
                                    }
                                    _streamReadContext.setCurrentName(strValue);
                                    _updateToken(JsonToken.PROPERTY_NAME);
                                    return true;
                                }
                                if (nameBytes[i] != _inputBuffer[ptr + i]) {
                                    break;
                                }
                                ++i;
                            }
                        }
                    }
                }
            }
            // 24-Jul-2026, tatu: [dataformats-binary#728] Cannot fall back to
            //    `nextToken()` here: we have already consumed one entry of
            //    expected-length Object (`expectMoreValues()` above) and
            //    `nextToken()` would consume another one. So decode name here.
            //    Note: cannot get `null` for end-of-input here since we are
            //    within Object, and `_handleEOF()` fails for that case.
            return (_updateToken(_decodePropertyName()) == JsonToken.PROPERTY_NAME)
                    && str.getValue().equals(currentName());
        }
        // otherwise just fall back to default handling; should occur rarely
        return (nextToken() == JsonToken.PROPERTY_NAME) && str.getValue().equals(currentName());
    }

    @Override
    public String nextName() throws JacksonException
    {
        if (_streamReadContext.inObject() && _currToken != JsonToken.PROPERTY_NAME) {
            if (_tokenIncomplete) {
                _skipIncomplete();
            }
            _tokenInputTotal = _currInputProcessed + _inputPtr;
            // need to clear retained values for previous token
            _clearRetainedValues();
            _tagValues.clear();
            // completed the whole Object?
            if (!_streamReadContext.expectMoreValues()) {
                _closeScope();
                _updateToken(JsonToken.END_OBJECT);
                return null;
            }
            // inlined "_decodeFieldName()"

            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _eofAsNextToken();
                }
            }
            int ch = _inputBuffer[_inputPtr++] & 0xFF;
            int type = (ch >> 5);
            int lowBits = ch & 0x1F;

            // One special case: need to consider tag as prefix first:
            while (type == 6) {
                _tagValues.add(_decodeTag(lowBits));
                if (_inputPtr >= _inputEnd) {
                    if (!loadMore()) {
                        _eofAsNextToken();
                        return null;
                    }
                }
                ch = _inputBuffer[_inputPtr++] & 0xFF;
                type = (ch >> 5);
                lowBits = ch & 0x1F;
            }

            // offline non-String cases, as they are expected to be rare
            if (type != CBORConstants.MAJOR_TYPE_TEXT) {
                if (ch == 0xFF) { // end-of-object, common
                    if (!_streamReadContext.hasExpectedLength()) {
                        _closeScope();
                        _updateToken(JsonToken.END_OBJECT);
                        return null;
                    }
                    _reportUnexpectedBreak();
                }
                String name = _decodeNonStringName(ch, _tagValues);
                _updateToken(JsonToken.PROPERTY_NAME);
                return name;
            }
            final int lenMarker = ch & 0x1F;
            _sharedString = null;
            String name;
            // 24-Jul-2026, tatu: [dataformats-binary#735] Actual byte length of the name,
            //    needed for "stringref" decision: the 5-bit marker is the length itself
            //    only for values 0 - 23. Stays negative for chunked (indefinite length)
            //    names: no separate check needed for those since every case of
            //    `shouldReferenceString()` requires a minimum length, so a negative
            //    length can never be referenced
            int nameLen = lenMarker;
            if (lenMarker <= 23) {
                // NOTE: [dataformats-binary#725] `maxNameLength` NOT enforced for
                //   these shortest (at most 23 bytes) names; see
                //   `_decodePropertyName()` for details on approximate enforcement
                if (lenMarker == 0) {
                    name = "";
                } else {
                    if ((_inputEnd - _inputPtr) < lenMarker) {
                        _loadToHaveAtLeast(lenMarker);
                    }
                    if (_symbolsCanonical) {
                        name = _findDecodedFromSymbols(lenMarker);
                        if (name != null) {
                            _inputPtr += lenMarker;
                        } else {
                            name = _decodeContiguousName(lenMarker);
                            name = _addDecodedToSymbols(lenMarker, name);
                        }
                    } else {
                        name = _decodeContiguousName(lenMarker);
                    }
                }
            } else {
                nameLen = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_TEXT, lenMarker);
                if (nameLen < 0) {
                    name = _decodeChunkedName();
                } else {
                    // 24-Jul-2026, tatu: [dataformats-binary#725] Validate before
                    //    decoding (or even reading) content
                    _streamReadConstraints.validateNameLength(nameLen);
                    name = _decodeLongerName(nameLen);
                }
            }
            if (!_stringRefs.empty() &&
                    shouldReferenceString(_stringRefs.peek().stringRefs.size(), nameLen)) {
                _stringRefs.peek().stringRefs.add(name);
                _sharedString = name;
            }
            _streamReadContext.setCurrentName(name);
            _updateToken(JsonToken.PROPERTY_NAME);
            return name;
        }
        // otherwise just fall back to default handling; should occur rarely
        return (nextToken() == JsonToken.PROPERTY_NAME) ? currentName() : null;
    }

    // 03-Feb-2023, tatu: Original before String-Refs PR
    /*
    @Override
    public boolean nextName(SerializableString str) throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting field name, so handle that first:
        if (_streamReadContext.inObject() && _currToken != JsonToken.PROPERTY_NAME) {
            if (_tokenIncomplete) {
                _skipIncomplete();
            }
            _tokenInputTotal = _currInputProcessed + _inputPtr;
            _clearRetainedValues();
            _tagValues.clear();
            // completed the whole Object?
            if (!_streamReadContext.expectMoreValues()) {
                _streamReadContext = _streamReadContext.getParent();
                _updateToken(JsonToken.END_OBJECT);
                return false;
            }
            byte[] nameBytes = str.asUnquotedUTF8();
            final int byteLen = nameBytes.length;
            // fine; require room for up to 2-byte marker, data itself
            int ptr = _inputPtr;
            if ((ptr + byteLen + 1) < _inputEnd) {
                final int ch = _inputBuffer[ptr++];
                // only handle usual textual type
                if (((ch >> 5) & 0x7) == CBORConstants.MAJOR_TYPE_TEXT) {
                    int len = ch & 0x1F;
                    if (len <= 24) {
                        if (len == 23) {
                            len = _inputBuffer[ptr++] & 0xFF;
                        }
                        if (len == byteLen) {
                            for (int i = 0; i < len; ++i) {
                                if (nameBytes[i] != _inputBuffer[ptr+i]) {
                                    return str.getValue().equals(nextName());
                                }
                            }
                            _inputPtr = ptr + byteLen;
                            _streamReadContext.setCurrentName(str.getValue());
                            _updateToken(JsonToken.PROPERTY_NAME);
                            return true;
                        }
                    }
                }
            }
        }
        // otherwise just fall back to default handling; should occur rarely
        return str.getValue().equals(nextName());
    }
    */

    // 06-Apr-2023, tatu: Before Jackson 2.15, we had optimized variant, but
    //    due to sheer complexity this was removed from 2.15 to avoid subtle
    //    bugs (like [dataformats-binary#372]
    @Override
    public int nextNameMatch(PropertyNameMatcher matcher) throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting field name, so handle that first:
        if ((_currToken == JsonToken.PROPERTY_NAME) || !_streamReadContext.inObject()) {
            nextToken();
            return PropertyNameMatcher.MATCH_ODD_TOKEN;
        }

        if (_tokenIncomplete) {
            _skipIncomplete();
        }
        _tokenInputTotal = _currInputProcessed + _inputPtr;
        _clearRetainedValues();
        _tagValues.clear();
        _sharedString = null;
        // completed the whole Object?
        if (!_streamReadContext.expectMoreValues()) {
            _closeScope();
            _updateToken(JsonToken.END_OBJECT);
            return PropertyNameMatcher.MATCH_END_OBJECT;
        }
        // inlined "_decodeFieldName()"

        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        int type = (ch >> 5);
        int lowBits = ch & 0x1F;

        // One special case: need to consider tag as prefix first:
        while (type == 6) {
            _tagValues.add(_decodeTag(lowBits));
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _eofAsNextToken();
                    return PropertyNameMatcher.MATCH_ODD_TOKEN;
                }
            }
            ch = _inputBuffer[_inputPtr++] & 0xFF;
            type = (ch >> 5);
            lowBits = ch & 0x1F;
        }

        // offline non-String cases, as they are expected to be rare
        if (type != CBORConstants.MAJOR_TYPE_TEXT) {
            if (ch == 0xFF) { // end-of-object, common
                if (!_streamReadContext.hasExpectedLength()) {
                    _closeScope();
                    _updateToken(JsonToken.END_OBJECT);
                    return PropertyNameMatcher.MATCH_END_OBJECT;
                }
                _reportUnexpectedBreak();
            }
            return _nextNameNonText(matcher, ch);
        }
        final int lenMarker = ch & 0x1F;
        // also off-line handling of long(er) names or will create a stringref
        if (lenMarker > 23 || (!_stringRefs.empty() &&
                shouldReferenceString(_stringRefs.peek().stringRefs.size(), lenMarker))) {
            return _nextNameLong(matcher, lenMarker);
        }
        if (lenMarker == 0) {
            return _nextNameEmpty(matcher);
        }
        int match = _nextFieldOptimized(matcher, lenMarker);
        if (match < 0) { // miss...
            // but if not matched by matcher we got, need to still decode
            return _nextFieldDecodeAndAdd(matcher, lenMarker);
        }
        _inputPtr += lenMarker;
        final String name = matcher.nameLookup()[match];
        _streamReadContext.setCurrentName(name);
        _updateToken(JsonToken.PROPERTY_NAME);
        return match;
    }

    private int _nextFieldDecodeAndAdd(PropertyNameMatcher matcher, int len) throws JacksonException
    {
        // 27-Nov-2017, tatu: May already be in main shared symbol table, need to check...
        // [dataformats-binary#876]: decode via same symbol table lookup as `nextToken()`
        final String name = _decodeLongerName(len);
        _streamReadContext.setCurrentName(name);
        _updateToken(JsonToken.PROPERTY_NAME);
        // 07-Feb-2017, tatu: May actually have match in non-quad part (esp. for case-insensitive)
        return matcher.matchName(name);
    }

    private int _nextNameNonText(PropertyNameMatcher matcher, int ch) throws JacksonException
    {
        String name = _decodeNonStringName(ch, _tagValues); // NOTE: sets current name too
        _updateToken(JsonToken.PROPERTY_NAME);
        /// 15-Nov-2017, tatu: Is this correct? Copied from `nextName()` but...
        return matcher.matchName(name);
    }

    // For presumable rare case of ""
    private int _nextNameEmpty(PropertyNameMatcher matcher) throws JacksonException {
        _streamReadContext.setCurrentName("");
        _updateToken(JsonToken.PROPERTY_NAME);
        return matcher.matchName("");
    }

    private int _nextNameLong(PropertyNameMatcher matcher, int lenMarker) throws JacksonException
    {
        final int actualLen = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_TEXT, lenMarker);
        String name;
        if (actualLen < 0) {
            // NOTE: `_decodeChunkedName()` enforces `maxNameLength` incrementally
            name = _decodeChunkedName();
        } else {
            // 24-Jul-2026, tatu: [dataformats-binary#725] Validate before
            //    decoding (or even reading) content
            _streamReadConstraints.validateNameLength(actualLen);
            name = _decodeLongerName(actualLen);
            if (!_stringRefs.empty() &&
                    shouldReferenceString(_stringRefs.peek().stringRefs.size(), actualLen)) {
                _stringRefs.peek().stringRefs.add(name);
                _sharedString = name;
            }
        }
        _streamReadContext.setCurrentName(name);
        _updateToken(JsonToken.PROPERTY_NAME);
        return matcher.matchName(name);
    }

    private final int _nextFieldOptimized(PropertyNameMatcher matcher, final int len) throws JacksonException
    {
        if ((_inputEnd - _inputPtr) < len) {
            _loadToHaveAtLeast(len);
        }
        // [dataformats-binary#887]: last quad padded (same as with symbol table
        // lookups), as expected by `BinaryNameMatcher` constructed by `CBORFactory`;
        // otherwise leading NUL bytes of last quad would be lost
        // First: maybe we already have this name decoded?
        if (len < 5) {
            int inPtr = _inputPtr;
            final byte[] inBuf = _inputBuffer;
            int q = _padQuadForNulls(inBuf[inPtr]);
            if (len > 1) {
                q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                if (len > 2) {
                    q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                    if (len > 3) {
                        q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                    }
                }
            }
            return matcher.matchByQuad(q);
        }

        final byte[] inBuf = _inputBuffer;
        int inPtr = _inputPtr;

        // First quadbyte is easy
        int q1 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 9) {
            int q2 = _padQuadForNulls(inBuf[inPtr++]);
            int left = len - 5;
            if (left > 0) {
                q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                if (left > 1) {
                    q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                    if (left > 2) {
                        q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                    }
                }
            }
            return matcher.matchByQuad(q1, q2);
        }

        int q2 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 13) {
            int q3 = _padQuadForNulls(inBuf[inPtr++]);
            int left = len - 9;
            if (left > 0) {
                q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                if (left > 1) {
                    q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                    if (left > 2) {
                        q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                    }
                }
            }
            return matcher.matchByQuad(q1, q2, q3);
        }
        return _nextFieldFromSymbolsLong(matcher, len, q1, q2);
    }

    /**
     * Method for locating names longer than 8 bytes (in UTF-8)
     */
    private final int _nextFieldFromSymbolsLong(PropertyNameMatcher matcher,
            int len, int q1, int q2) throws JacksonException
    {
        // first, need enough buffer to store bytes as ints:
        {
            int bufLen = (len + 3) >> 2;
            if (bufLen > _quadBuffer.length) {
                _quadBuffer = _growArrayTo(_quadBuffer, bufLen);
            }
        }
        _quadBuffer[0] = q1;
        _quadBuffer[1] = q2;

        // then decode, full quads first
        int offset = 2;
        int inPtr = _inputPtr+8;
        len -= 8;

        final byte[] inBuf = _inputBuffer;
        do {
            _quadBuffer[offset++] = _decodeQuad(inBuf, inPtr);
            inPtr += 4;
        } while ((len -= 4) > 3);
        // and then leftovers
        if (len == 0) {
            // [dataformats-binary#868]: full last quad starting with 0xFF would match
            //   padded last quad of a shorter name
            if ((_quadBuffer[offset-1] >>> 24) == 0xFF) {
                throw _invalidNameByte(0xFF);
            }
        } else {
            int q = _padQuadForNulls(inBuf[inPtr]);
            if (len > 1) {
                q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                if (len > 2) {
                    q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                }
            }
            _quadBuffer[offset++] = q;
        }
        return matcher.matchByQuad(_quadBuffer, offset);
//        return _symbols.findName(_quadBuffer, offset);
    }

    /*
    /**********************************************************
    /* Public API, traversal, optimized: nextXxxValue
    /**********************************************************
     */

    @Override
    public String nextStringValue() throws JacksonException
    {
        if (nextToken() == JsonToken.VALUE_STRING) {
            return getString();
        }
        return null;
    }

    @Override
    public int nextIntValue(int defaultValue) throws JacksonException
    {
        if (nextToken() == JsonToken.VALUE_NUMBER_INT) {
            return getIntValue();
        }
        return defaultValue;
    }

    @Override
    public long nextLongValue(long defaultValue) throws JacksonException
    {
        if (nextToken() == JsonToken.VALUE_NUMBER_INT) {
            return getLongValue();
        }
        return defaultValue;
    }

    @Override
    public Boolean nextBooleanValue() throws JacksonException
    {
        JsonToken t = nextToken();
        if (t == JsonToken.VALUE_TRUE) {
            return Boolean.TRUE;
        }
        if (t == JsonToken.VALUE_FALSE) {
            return Boolean.FALSE;
        }
        return null;
    }

    /*
    /**********************************************************
    /* Public API, access to token information, text
    /**********************************************************
     */

    /**
     * Method for accessing textual representation of the current event;
     * if no current event (before first call to {@link #nextToken}, or
     * after encountering end-of-input), returns null.
     * Method can be called for any event.
     */
    @Override
    public String getString() throws JacksonException
    {
        JsonToken t = _currToken;
        if (_tokenIncomplete) {
            if (t == JsonToken.VALUE_STRING) {
                return _finishTextToken(_typeByte);
            }
        }
        if (t == JsonToken.VALUE_STRING) {
            return _sharedString == null ? _textBuffer.contentsAsString() : _sharedString;
        }
        if (t == null) { // null only before/after document
            return null;
        }
        if (t == JsonToken.PROPERTY_NAME) {
            return _streamReadContext.currentName();
        }
        if (t.isNumeric()) {
            return _getNumberValue().toString();
        }
        return _currToken.asString();
    }

    @Override
    public char[] getStringCharacters() throws JacksonException
    {
        if (_currToken != null) { // null only before/after document
            // Binary values have no textual representation: avoid decoding them
            if (_tokenIncomplete && (_currToken != JsonToken.VALUE_EMBEDDED_OBJECT)) {
                _finishToken();
            }
            if (_currToken == JsonToken.VALUE_STRING) {
                return _sharedString == null ? _textBuffer.getTextBuffer() : _sharedString.toCharArray();
            }
            if (_currToken == JsonToken.PROPERTY_NAME) {
                return _streamReadContext.currentName().toCharArray();
            }
            if ((_currToken == JsonToken.VALUE_NUMBER_INT)
                    || (_currToken == JsonToken.VALUE_NUMBER_FLOAT)) {
                return _getNumberValue().toString().toCharArray();
            }
            return _currToken.asCharArray();
        }
        return null;
    }

    @Override
    public int getStringLength() throws JacksonException
    {
        if (_currToken != null) { // null only before/after document
            // Binary values have no textual representation: avoid decoding them
            if (_tokenIncomplete && (_currToken != JsonToken.VALUE_EMBEDDED_OBJECT)) {
                _finishToken();
            }
            if (_currToken == JsonToken.VALUE_STRING) {
                return _sharedString == null ? _textBuffer.size() : _sharedString.length();
            }
            if (_currToken == JsonToken.PROPERTY_NAME) {
                return _streamReadContext.currentName().length();
            }
            if ((_currToken == JsonToken.VALUE_NUMBER_INT)
                    || (_currToken == JsonToken.VALUE_NUMBER_FLOAT)) {
                return _getNumberValue().toString().length();
            }
            final char[] ch = _currToken.asCharArray();
            if (ch != null) {
                return ch.length;
            }
        }
        return 0;
    }

    @Override
    public int getStringOffset() throws JacksonException {
        return 0;
    }

    @Override
    public String getValueAsString() throws JacksonException
    {
        // inlined 'getText()' for common case of having String
        if (_tokenIncomplete) {
            if (_currToken == JsonToken.VALUE_STRING) {
                return _finishTextToken(_typeByte);
            }
        }
        if (_currToken == JsonToken.VALUE_STRING) {
            return _sharedString == null ? _textBuffer.contentsAsString() : _sharedString;
        }
        if (_currToken == JsonToken.PROPERTY_NAME) {
            return currentName();
        }
        if (_currToken == null || _currToken == JsonToken.VALUE_NULL || !_currToken.isScalarValue()) {
            return null;
        }
        return getString();
    }

    @Override
    public String getValueAsString(String defaultValue) throws JacksonException
    {
        if (_currToken != JsonToken.VALUE_STRING) {
            if (_currToken == JsonToken.PROPERTY_NAME) {
                return currentName();
            }
            if (_currToken == null || _currToken == JsonToken.VALUE_NULL || !_currToken.isScalarValue()) {
                return defaultValue;
            }
        }
        return getString();
    }

    @Override
    public int getString(Writer writer) throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            if (_tokenIncomplete) {
                _finishToken();
            }
            try {
                if (_sharedString == null) {
                    return _textBuffer.contentsToWriter(writer);
                }
                writer.write(_sharedString);
                return _sharedString.length();
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
        }
        // [dataformats-binary#844]: only String values are decoded into
        // `_textBuffer`; others (numbers, names, markers) go via `getString()`
        // (which returns `null` for binary values, without decoding them)
        return super.getString(writer);
    }

    /*
    /**********************************************************
    /* Public API, access to token information, binary
    /**********************************************************
     */

    @Override
    public byte[] getBinaryValue(Base64Variant b64variant) throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT ) {
            if (_tokenIncomplete) {
                _finishToken();
            }
        } else  if (_currToken == JsonToken.VALUE_STRING) {
            return _getBinaryFromString(b64variant);
        } else {
            throw _constructReadException(
"Current token (%s) not VALUE_EMBEDDED_OBJECT or VALUE_STRING, can not access as binary",
                    currentToken());
        }
        return _binaryValue;
    }

    @Override
    public Object getEmbeddedObject() throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT) {
            if (_simpleValue != null) {
                return _simpleValue;
            }
            return _binaryValue;
        }
        return null;
    }

    @Override
    public int readBinaryValue(Base64Variant b64variant, OutputStream out) throws JacksonException
    {
        if (_currToken != JsonToken.VALUE_EMBEDDED_OBJECT) {
            if (_currToken == JsonToken.VALUE_STRING) {
                // 26-Jun-2021, tatu: Not optimized; could make streaming if we
                //    really want in future
                final byte[] b = _getBinaryFromString(b64variant);
                final int len = b.length;
                try {
                    out.write(b, 0, len);
                } catch (IOException e) {
                    throw _wrapIOFailure(e);
                }
                return len;
            }
            throw _constructReadException(
"Current token (%s) not VALUE_EMBEDDED_OBJECT or VALUE_STRING, can not access as binary",
                    currentToken());
        }
        if (!_tokenIncomplete) { // someone already decoded or read
            if (_binaryValue == null) { // if this method called twice in a row
                return 0;
            }
            final int len = _binaryValue.length;
            try {
                out.write(_binaryValue, 0, len);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            return len;
        }

        _tokenIncomplete = false;
        int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_BYTES, _typeByte & 0x1F);
        if (!_stringRefs.empty()) {
            try {
                out.write(_finishBytes(len));
                return len;
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
        }

        if (len >= 0) { // non-chunked
            return _readAndWriteBytes(out, len);
        }
        // Chunked...
        int total = 0;
        while (true) {
            len = _decodeChunkLength(CBORConstants.MAJOR_TYPE_BYTES);
            if (len < 0) {
                return total;
            }
            total += _readAndWriteBytes(out, len);
        }
    }

    private int _readAndWriteBytes(OutputStream out, final int total) throws JacksonException
    {
        int left = total;
        while (left > 0) {
            int avail = _inputEnd - _inputPtr;
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _reportIncompleteBinaryRead(total, total-left);
                }
                avail = _inputEnd - _inputPtr;
            }
            int count = Math.min(avail, left);
            try {
                out.write(_inputBuffer, _inputPtr, count);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            _inputPtr += count;
            left -= count;
        }
        _tokenIncomplete = false;
        return total;
    }

    // @since 2.13
    private final byte[] _getBinaryFromString(Base64Variant variant) throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
        if (_binaryValue == null) {
            // 26-Jun-2021, tatu: Copied from ParserBase
            ByteArrayBuilder builder = _getByteArrayBuilder();
            _decodeBase64(getString(), builder, variant);
            _binaryValue = builder.toByteArray();
        }
        return _binaryValue;
    }

    /**
     * Checking whether the current token represents an {@code undefined} value ({@code 0xF7}).
     * <p>
     * This method allows distinguishing between real {@code null} and {@code undefined},
     * even if {@link CBORReadFeature#READ_UNDEFINED_AS_EMBEDDED_OBJECT} is disabled
     * and the token is reported as {@link JsonToken#VALUE_NULL}.
     *
     * @return {@code true} if current token is an {@code undefined}, {@code false} otherwise
     */
    public boolean isUndefined() {
        if ((_currToken == JsonToken.VALUE_NULL) || (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT)) {
            return (_inputBuffer != null)
                    && (_inputBuffer[_inputPtr - 1] & 0xFF) == SIMPLE_VALUE_UNDEFINED;
        }
        return false;
    }

    /*
    /**********************************************************************
    /* Numeric accessors of public API
    /**********************************************************************
     */

    @Override // since 2.9
    public boolean isNaN() {
        if (_currToken == JsonToken.VALUE_NUMBER_FLOAT) {
            if ((_numTypesValid & NR_DOUBLE) != 0) {
                return !Double.isFinite(_numberDouble);
            }
            if ((_numTypesValid & NR_FLOAT) != 0) {
                return !Float.isFinite(_numberFloat);
            }
        }
        return false;
    }

    @Override
    public Number getNumberValue() throws JacksonException
    {
        final Number n = _getNumberValue();
        // [dataformats-binary#940]: limit scale of exposed `BigDecimal`s
        if (n instanceof BigDecimal bd) {
            _validateBigDecimalScale(bd);
        }
        return n;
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
        if (_numTypesValid == NR_UNKNOWN) {
            _checkNumericValue(); // will also check event type
        }
        // Separate types for int types
        if (_currToken == JsonToken.VALUE_NUMBER_INT) {
            if ((_numTypesValid & NR_INT) != 0) {
                return _numberInt;
            }
            if ((_numTypesValid & NR_LONG) != 0) {
                return _numberLong;
            }
            if ((_numTypesValid & NR_BIGINT) != 0) {
                return _numberBigInt;
            }
            // Shouldn't get this far but if we do
            return _numberBigDecimal;
        }

        // And then floating point types. But here optimal type
        // needs to be big decimal, to avoid losing any data?
        if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            return _numberBigDecimal;
        }
        if ((_numTypesValid & NR_DOUBLE) != 0) {
            return _numberDouble;
        }
        if ((_numTypesValid & NR_FLOAT) == 0) { // sanity check
            _throwInternal();
        }
        return _numberFloat;
    }

    @Override // @since 2.12 -- for (most?) binary formats exactness guaranteed anyway
    public final Number getNumberValueExact() throws JacksonException {
        return getNumberValue();
    }

    @Override
    public NumberType getNumberType() throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_NUMBER_INT) {
            if ((_numTypesValid & NR_INT) != 0) {
                return NumberType.INT;
            }
            if ((_numTypesValid & NR_LONG) != 0) {
                return NumberType.LONG;
            }
            return NumberType.BIG_INTEGER;
        }
        /* And then floating point types. Here optimal type
         * needs to be big decimal, to avoid losing any data?
         * However... using BD is slow, so let's allow returning
         * double as type if no explicit call has been made to access
         * data as BD?
         */
        if (_currToken == JsonToken.VALUE_NUMBER_FLOAT) {
            if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
                return NumberType.BIG_DECIMAL;
            }
            if ((_numTypesValid & NR_DOUBLE) != 0) {
                return NumberType.DOUBLE;
            }
            return NumberType.FLOAT;
        }
        return null;
    }

    @Override
    public NumberTypeFP getNumberTypeFP() throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_NUMBER_FLOAT) {
            if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
                return NumberTypeFP.BIG_DECIMAL;
            }
            if ((_numTypesValid & NR_DOUBLE) != 0) {
                return NumberTypeFP.DOUBLE64;
            }
            if ((_numTypesValid & NR_FLOAT) != 0) {
                return NumberTypeFP.FLOAT32;
            }
        }
        return NumberTypeFP.UNKNOWN;
    }

//    public int getIntValue() throws JacksonException

//    public long getLongValue() throws JacksonException

//    public BigInteger getBigIntegerValue() throws JacksonException

    @Override
    public float getFloatValue() throws JacksonException
    {
        if ((_numTypesValid & NR_FLOAT) == 0) {
            if (_numTypesValid == NR_UNKNOWN) {
                _checkNumericValue();
            }
            convertNumberToFloat();
        }
        // Bounds/range checks would be tricky here, so let's not bother even trying...
        /*
        if (value < -Float.MAX_VALUE || value > MAX_FLOAT_D) {
            _reportError("Numeric value ("+getText()+") out of range of Java float");
        }
        */
        return _numberFloat;
    }

//    public double getDoubleValue() throws JacksonException

//    public BigDecimal getDecimalValue() throws JacksonException

    // Not needed since no lazy decoding for numbers
    @Override
    protected void _parseNumericValue(int expType) throws JacksonException {
        _throwInternal();
    }

    // Not needed since no lazy decoding for numbers
    @Override
    protected int _parseIntValue() throws JacksonException {
        _throwInternal();
        return 0;
    }

    /*
    /**********************************************************************
    /* Numeric conversions
    /**********************************************************************
     */

    protected void _checkNumericValue() throws JacksonException
    {
        // Int or float?
        if (_currToken != JsonToken.VALUE_NUMBER_INT && _currToken != JsonToken.VALUE_NUMBER_FLOAT) {
            throw _constructReadException("Current token (%s) not numeric, cannot use numeric value accessors",
                    _currToken);
        }
    }

    @Override // due to addition of Float as type
    protected void convertNumberToInt() throws JacksonException
    {
        // First, converting from long ought to be easy
        if ((_numTypesValid & NR_LONG) != 0) {
            // Let's verify it's lossless conversion by simple roundtrip
            int result = (int) _numberLong;
            if (((long) result) != _numberLong) {
                _reportOverflowInt(String.valueOf(_numberLong));
            }
            _numberInt = result;
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            if (BI_MIN_INT.compareTo(_numberBigInt) > 0
                    || BI_MAX_INT.compareTo(_numberBigInt) < 0) {
                _reportOverflowInt(String.valueOf(_numberBigInt));
            }
            _numberInt = _numberBigInt.intValue();
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            // Need to check boundaries
            if (_numberDouble < MIN_INT_D || _numberDouble > MAX_INT_D) {
                _reportOverflowInt(String.valueOf(_numberDouble));
            }
            _numberInt = (int) _numberDouble;
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            if (_numberFloat < MIN_INT_D || _numberFloat > MAX_INT_D) {
                _reportOverflowInt(String.valueOf(_numberFloat));
            }
            _numberInt = (int) _numberFloat;
        } else if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            if (BD_MIN_INT.compareTo(_numberBigDecimal) > 0
                || BD_MAX_INT.compareTo(_numberBigDecimal) < 0) {
                _reportOverflowInt(String.valueOf(_numberBigDecimal));
            }
            _numberInt = _numberBigDecimal.intValue();
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_INT;
    }

    @Override // due to addition of Float as type
    protected void convertNumberToLong() throws JacksonException
    {
        if ((_numTypesValid & NR_INT) != 0) {
            _numberLong = (long) _numberInt;
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            if (BI_MIN_LONG.compareTo(_numberBigInt) > 0
                    || BI_MAX_LONG.compareTo(_numberBigInt) < 0) {
                _reportOverflowLong(String.valueOf(_numberBigInt));
            }
            _numberLong = _numberBigInt.longValue();
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            if (_numberDouble < MIN_LONG_D || _numberDouble > MAX_LONG_D) {
                _reportOverflowLong(String.valueOf(_numberDouble));
            }
            _numberLong = (long) _numberDouble;
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            if (_numberFloat < MIN_LONG_D || _numberFloat > MAX_LONG_D) {
                _reportOverflowLong(String.valueOf(_numberFloat));
            }
            _numberLong = (long) _numberFloat;
        } else if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            if (BD_MIN_LONG.compareTo(_numberBigDecimal) > 0
                || BD_MAX_LONG.compareTo(_numberBigDecimal) < 0) {
                _reportOverflowLong(String.valueOf(_numberBigDecimal));
            }
            _numberLong = _numberBigDecimal.longValue();
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_LONG;
    }

    @Override // due to addition of Float as type
    protected void convertNumberToBigInteger() throws JacksonException
    {
        if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            // here it'll just get truncated, no exceptions thrown
            _streamReadConstraints.validateBigIntegerScale(_numberBigDecimal.scale());
            _numberBigInt = _numberBigDecimal.toBigInteger();
        } else if ((_numTypesValid & NR_LONG) != 0) {
            _numberBigInt = BigInteger.valueOf(_numberLong);
        } else if ((_numTypesValid & NR_INT) != 0) {
            _numberBigInt = BigInteger.valueOf(_numberInt);
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            _numberBigInt = BigDecimal.valueOf(_numberDouble).toBigInteger();
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            _numberBigInt = BigDecimal.valueOf(_numberFloat).toBigInteger();
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_BIGINT;
    }

    @Override
    protected void convertNumberToFloat() throws JacksonException
    {
        // Note: this MUST start with more accurate representations, since we don't know which
        //  value is the original one (others get generated when requested)
        if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            _numberFloat = _numberBigDecimal.floatValue();
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            _numberFloat = _numberBigInt.floatValue();
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            _numberFloat = (float) _numberDouble;
        } else if ((_numTypesValid & NR_LONG) != 0) {
            _numberFloat = (float) _numberLong;
        } else if ((_numTypesValid & NR_INT) != 0) {
            _numberFloat = (float) _numberInt;
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_FLOAT;
    }

    @Override // due to addition of Float as type
    protected void convertNumberToDouble() throws JacksonException
    {
        // Note: this MUST start with more accurate representations, since we don't know which
        //  value is the original one (others get generated when requested)
        if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            _numberDouble = _numberBigDecimal.doubleValue();
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            _numberDouble = (double) _numberFloat;
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            _numberDouble = _numberBigInt.doubleValue();
        } else if ((_numTypesValid & NR_LONG) != 0) {
            _numberDouble = (double) _numberLong;
        } else if ((_numTypesValid & NR_INT) != 0) {
            _numberDouble = (double) _numberInt;
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_DOUBLE;
    }

    @Override // due to addition of Float as type
    protected void convertNumberToBigDecimal() throws JacksonException
    {
        // Note: this MUST start with more accurate representations, since we don't know which
        //  value is the original one (others get generated when requested)
        if ((_numTypesValid & (NR_DOUBLE | NR_FLOAT)) != 0) {
            // Let's parse from String representation, to avoid rounding errors that
            //non-decimal floating operations would incur
            final String text = getString();
            // 16-Jan-2024, tatu: OSS-Fuzz managed to trigger this; let's fail
            //   explicitly
            if (text == null) {
                _throwInternal();
            }
            _streamReadConstraints.validateFPLength(text.length());
            _numberBigDecimal = NumberInput.parseBigDecimal(
                    text, isEnabled(StreamReadFeature.USE_FAST_BIG_NUMBER_PARSER));
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            _numberBigDecimal = new BigDecimal(_numberBigInt);
        } else if ((_numTypesValid & NR_LONG) != 0) {
            _numberBigDecimal = BigDecimal.valueOf(_numberLong);
        } else if ((_numTypesValid & NR_INT) != 0) {
            _numberBigDecimal = BigDecimal.valueOf(_numberInt);
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_BIGDECIMAL;
    }

    /*
    /**********************************************************************
    /* Internal methods, secondary parsing
    /**********************************************************************
     */

    /**
     * Method called to finish parsing of a token so that token contents
     * are retriable
     */
    protected void _finishToken() throws JacksonException
    {
        _tokenIncomplete = false;
        _sharedString = null;
        int ch = _typeByte;
        final int type = ((ch >> 5) & 0x7);
        ch &= 0x1F;

        // Either String or byte[]
        if (type != CBORConstants.MAJOR_TYPE_TEXT) {
            if (type == CBORConstants.MAJOR_TYPE_BYTES) {
                _binaryValue = _finishBytes(_decodeExplicitLength(CBORConstants.MAJOR_TYPE_BYTES, ch));
                return;
            }
            // should never happen so
            _throwInternal();
        }

        // String value, decode
        final int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_TEXT, ch);

        if (len <= 0) {
            if (len < 0) {
                _finishChunkedText(false);
            } else {
                _textBuffer.resetWithEmpty();
            }
            return;
        }
        // 18-Jan-2024, tatu: For malicious input / Fuzzers, need to worry about overflow
        //    like Integer.MAX_VALUE
        final int available = _inputEnd - _inputPtr;

        if ((available >= len)
                // if not, could we read? NOTE: we do not require it, just attempt to read
                || _tryToLoadToHaveAtLeast(len)) {
            _finishShortText(len);
            return;
        }
        // If not enough space, need handling similar to chunked
        _finishLongText(len, false);
    }

    protected String _finishTextToken(int ch) throws JacksonException
    {
        _tokenIncomplete = false;
        _sharedString = null;
        final int type = ((ch >> 5) & 0x7);
        ch &= 0x1F;

        // sanity check
        if (type != CBORConstants.MAJOR_TYPE_TEXT) {
            // should never happen so
            _throwInternal();
        }

        // String value, decode
        final int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_TEXT, ch);
        if (len <= 0) {
            if (len == 0) {
                _textBuffer.resetWithEmpty();
                return "";
            }
            _finishChunkedText(false);
            return _textBuffer.contentsAsString();
        }

        // 19-Mar-2021, tatu: [dataformats-binary#259] shows the case where length
        //    we get is Integer.MAX_VALUE, leading to overflow. Could change values
        //    to longs but simpler to truncate "needed" (will never pass following test
        //    due to inputBuffer never being even close to that big).

        final int available = _inputEnd - _inputPtr;
        if ((available >= len)
            // if not, could we read? NOTE: we do not require it, just attempt to read
                || _tryToLoadToHaveAtLeast(len)) {
            return _finishShortText(len);
        }
        // If not enough space, need handling similar to chunked
        return _finishLongText(len, false);
    }

    private final String _finishShortText(int len) throws JacksonException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        if (outBuf.length <= len) { // one minor complication
            // +1 to catch possible broken 4-byte UTF-8 code point (which
            // expands to 2 chars, unlike 1 - 3 byte ones) at the end
            outBuf = _textBuffer.expandCurrentSegment(len+1);
        }

        StringRefList stringRefs = null;
        if (!_stringRefs.empty() &&
                shouldReferenceString(_stringRefs.peek().stringRefs.size(), len)) {
            stringRefs = _stringRefs.peek();
        }

        int outPtr = 0;
        int inPtr = _inputPtr;
        final int start = inPtr;
        _inputPtr += len;
        final byte[] inputBuf = _inputBuffer;

        // Let's actually do a tight loop for ASCII first -- but only SCAN, without
        // writing chars: all-ASCII is the common case and can then be constructed
        // straight from input bytes, skipping the char[] round-trip entirely.
        final int end = _inputPtr;
        while (inPtr < end && inputBuf[inPtr] >= 0) {
            ++inPtr;
        }
        if (inPtr == end) { // all ASCII
            // [dataformats-binary#624] Minor optimization: can directly
            // construct String; faster in JDK 17+
            String str = _textBuffer.resetWithASCII(inputBuf, start, len);
            if (stringRefs != null) {
                stringRefs.stringRefs.add(str);
                _sharedString = str;
            }
            return str;
        }
        // Not all ASCII: materialize the ASCII prefix just scanned, then decode rest
        while (outPtr < (inPtr - start)) {
            outBuf[outPtr] = (char) inputBuf[start + outPtr];
            ++outPtr;
        }
        int i;
        final int[] codes = UTF8_UNIT_CODES;
        do {
            i = inputBuf[inPtr++] & 0xFF;
            int code = codes[i];
            if (code != 0) {
                // 05-Jul-2021, tatu: As per [dataformats-binary#289] need to
                //     be careful wrt end-of-buffer truncated codepoints
                if ((inPtr + code) > end) {
                    final int firstCharOffset = len - (end - inPtr) - 1;
                    _reportTruncatedUTF8InString(len, firstCharOffset, i, code);
                }

                switch (code) {
                    // Validation per #866 (Avro): signed compares of raw bytes (continuation
                    // bytes 0x80 - 0xBF are -128 to -65), range checks keyed on lead byte,
                    // single cold error path that re-checks sequence for exact message
                    case 1: {
                        final int c2 = inputBuf[inPtr++];
                        if (c2 >= -64) {
                            _reportInvalidOther(c2 & 0xFF, inPtr);
                        }
                        i = ((i & 0x1F) << 6) | (c2 & 0x3F);
                    }
                    break;
                    case 2: {
                        final int c2 = inputBuf[inPtr];
                        final int c3 = inputBuf[inPtr+1];
                        // 0xE0 needs 0xA0+ (else overlong), 0xED below 0xA0 (else surrogate)
                        if ((c2 >= -64) || (c3 >= -64)
                                || ((i == 0xE0) && (c2 < -96)) || ((i == 0xED) && (c2 >= -96))) {
                            _reportInvalidUTF8InBuffer(inputBuf, inPtr, i, 2, false);
                        }
                        inPtr += 2;
                        i = ((i & 0x0F) << 12) | ((c2 & 0x3F) << 6) | (c3 & 0x3F);
                    }
                    break;
                    case 3: {
                        // [dataformats-binary#860]: validate continuation bytes too
                        final int c2 = inputBuf[inPtr];
                        final int c3 = inputBuf[inPtr+1];
                        final int c4 = inputBuf[inPtr+2];
                        // 0xF0 needs 0x90+ (else overlong), 0xF4 below 0x90 (else > U+10FFFF)
                        if ((c2 >= -64) || (c3 >= -64) || (c4 >= -64)
                                || ((i == 0xF0) && (c2 < -112)) || ((i == 0xF4) && (c2 >= -112))) {
                            _reportInvalidUTF8InBuffer(inputBuf, inPtr, i, 3, false);
                        }
                        inPtr += 3;
                        i = ((i & 0x07) << 18) | ((c2 & 0x3F) << 12)
                            | ((c3 & 0x3F) << 6) | (c4 & 0x3F);
                        // note: this is the codepoint value; need to split, too
                        i -= 0x10000;
                        outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                        i = 0xDC00 | (i & 0x3FF);
                    }
                    break;
                    default: // invalid
                        _reportInvalidInitial(i, inPtr);
                }
            }
            outBuf[outPtr++] = (char) i;
        } while (inPtr < end);
        // 11-Jan-2024, tatu: Not the best way to deal with malformed last
        //    character, but let's try this wrt
        //    https://bugs.chromium.org/p/oss-fuzz/issues/detail?id=35979
        if (inPtr > end) {
            throw _constructReadException("Malformed UTF-8 character at the end of a (non-chunked) text segment");
        }
        String str = _textBuffer.setCurrentAndReturn(outPtr);
        if (stringRefs != null) {
            stringRefs.stringRefs.add(str);
            _sharedString = str;
        }
        return str;
    }

    /**
     * @param isName Whether content being decoded is that of an Object property
     *   name (and not a String value): if so, "stringref" bookkeeping is left to
     *   the caller ({@code _decodePropertyName()} / {@code nextName()} /
     *   {@code _nextNameLong()}), which already adds names to the reference table
     *   -- doing it here as well would give a single name two indexes
     *
     * @since 2.18.10
     */
    private final String _finishLongText(int len, boolean isName) throws JacksonException
    {
        // 24-Jul-2026, tatu: [dataformats-binary#733] Need to check this before
        //    decoding: `len` is decremented by the loop below (down to -1)
        StringRefList stringRefs = null;
        if (!isName && !_stringRefs.empty() &&
                shouldReferenceString(_stringRefs.peek().stringRefs.size(), len)) {
            stringRefs = _stringRefs.peek();
        }
        // First a tight loop for ASCII.
        len = _finishLongTextAscii(len);
        char[] outBuf = _textBuffer.getBufferWithoutReset();
        int outPtr = _textBuffer.getCurrentSegmentSize();
        int outEnd = outBuf.length;
        final int[] codes = UTF8_UNIT_CODES;

        while (--len >= 0) {
            int c = _nextByte() & 0xFF;
            int code = codes[c];
            if (code == 0 && outPtr < outEnd) {
                outBuf[outPtr++] = (char) c;
                continue;
            }
            if ((len -= code) < 0) { // may need to improve error here but...
                throw _constructReadException("Malformed UTF-8 character at the end of a long (non-chunked) text segment");
            }

            switch (code) {
            case 0:
                break;
            case 1: // 2-byte UTF
                {
                    int d = _nextByte();
                    if ((d & 0xC0) != 0x080) {
                        _reportInvalidOther(d & 0xFF, _inputPtr);
                    }
                    c = ((c & 0x1F) << 6) | (d & 0x3F);
                }
                break;
            case 2: // 3-byte UTF
                c = _decodeUTF8_3(c, isName);
                break;
            case 3: // 4-byte UTF
                c = _decodeUTF8_4(c, isName);
                if (outPtr >= outBuf.length) {
                    outBuf = _textBuffer.finishCurrentSegment();
                    outPtr = 0;
                    outEnd = outBuf.length;
                }
                // Let's add first part right away:
                outBuf[outPtr++] = (char) (0xD800 | (c >> 10));
                c = 0xDC00 | (c & 0x3FF);
                // And let the other char output down below
                break;
            default:
                // Is this good enough error message?
                _reportInvalidInitial(c);
            }
            // Need more room?
            if (outPtr >= outEnd) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
                outEnd = outBuf.length;
            }
            // Ok, let's add char to output:
            outBuf[outPtr++] = (char) c;
        }
        String str = _textBuffer.setCurrentAndReturn(outPtr);
        if (stringRefs != null) {
            stringRefs.stringRefs.add(str);
            _sharedString = str;
        }
        return str;
    }

    /**
     * Consumes as many ascii chars as possible in a tight loop.
     * Returns the amount of bytes remaining.
     */
    private final int _finishLongTextAscii(int len) throws JacksonException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        final byte[] input = _inputBuffer;
        int outPtr = 0;
        while (len > 0) {
            // load as much input as possible
            int size = Math.min(len, Math.min((outBuf.length - outPtr), input.length));
            if (!_tryToLoadToHaveAtLeast(size)) {
                // [dataformats-binary#568]: sync TextBuffer before returning so
                // the caller sees any chars already written in previous iterations.
                _textBuffer.setCurrentLength(outPtr);
                return len;
            }
            int outEnd = size + outPtr;
            int inPtr = _inputPtr;
            int i = 0;
            // Tight loop to copy into the output buffer, bail if a non-ascii char is found
            while (outPtr < outEnd && i >= 0) {
                i = input[inPtr++];
                outBuf[outPtr++] = (char) i;
            }
            // Found a non-ascii char, correct pointers and return to the caller.
            if (i < 0) {
                --outPtr;
                _inputPtr = inPtr - 1;
                _textBuffer.setCurrentLength(outPtr);
                // `len` was already decremented for all previous iterations; subtract only
                // the bytes consumed in THIS iteration (= _inputPtr), since
                // _tryToLoadToHaveAtLeast always resets _inputPtr to 0 before the inner loop.
                return len - _inputPtr;
            }
            _inputPtr = inPtr;
            if (outPtr >= outBuf.length) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
            }
            len -= size;
        }
        _textBuffer.setCurrentLength(outPtr);
        return len;
    }

    /**
     * @param isName Whether content being decoded is that of an Object property
     *   name (and not a String value): if so, {@code maxNameLength} constraint
     *   is enforced, incrementally, as chunks are encountered
     */
    private final void _finishChunkedText(boolean isName) throws JacksonException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        int outPtr = 0;
        final int[] codes = UTF8_UNIT_CODES;
        int outEnd = outBuf.length;
        final byte[] input = _inputBuffer;
        // 24-Jul-2026, tatu: [dataformats-binary#725] Length of a chunked name
        //    is only known chunk by chunk; use `long` to avoid overflow with
        //    bogus chunk lengths
        long nameBytes = 0L;

        _chunkEnd = _inputPtr;
        _chunkLeft = 0;

        while (true) {
            // at byte boundary fine to get break marker, hence different:
            if (_inputPtr >= _chunkEnd) {
                // end of chunk? get a new one, if there is one; if not, we are done
                if (_chunkLeft == 0) {
                    int len = _decodeChunkLength(CBORConstants.MAJOR_TYPE_TEXT);
                    if (len <= 0) { // fine at this point (but not later)
                        // 01-Apr-2021 (sic!), tatu: 0-byte length legal if nonsensical
                        if (len == 0) {
                            continue;
                        }
                        break;
                    }
                    if (isName) {
                        nameBytes += len;
                        _streamReadConstraints.validateNameLength(_clampToInt(nameBytes));
                    }
                    int end = _inputPtr + len;
                    if (end <= _inputEnd) { // all within buffer
                        _chunkLeft = 0;
                        _chunkEnd = end;
                    } else { // stretches beyond
                        _chunkLeft = (end - _inputEnd);
                        _chunkEnd = _inputEnd;
                    }
                    // start of a new chunk
                    // First a tight loop for ASCII.
                    _textBuffer.setCurrentLength(outPtr);
                    if (_finishChunkedTextAscii()) {
                        // chunk fully consumed, let's get the next one
                        outBuf = _textBuffer.getBufferWithoutReset();
                        outPtr = _textBuffer.getCurrentSegmentSize();
                        outEnd = outBuf.length;
                        continue;
                    }
                    outBuf = _textBuffer.getBufferWithoutReset();
                    outPtr = _textBuffer.getCurrentSegmentSize();
                    outEnd = outBuf.length;
                }
                // besides of which just need to ensure there's content
                _loadMoreForChunkIfNeeded();
            }
            int c = input[_inputPtr++] & 0xFF;
            int code = codes[c];
            if (code == 0 && outPtr < outEnd) {
                outBuf[outPtr++] = (char) c;
                continue;
            }

            switch (code) {
                case 0:
                    break;
                case 1: // 2-byte UTF
                {
                    int d = _nextChunkedByte();
                    if ((d & 0xC0) != 0x080) {
                        _reportInvalidOther(d & 0xFF, _inputPtr);
                    }
                    c = ((c & 0x1F) << 6) | (d & 0x3F);
                }
                break;
                case 2: // 3-byte UTF
                    c = _decodeChunkedUTF8_3(c, isName);
                    break;
                case 3: // 4-byte UTF
                    c = _decodeChunkedUTF8_4(c, isName);
                    // Let's add first part right away:
                    if (outPtr >= outBuf.length) {
                        outBuf = _textBuffer.finishCurrentSegment();
                        outPtr = 0;
                        outEnd = outBuf.length;
                    }
                    outBuf[outPtr++] = (char) (0xD800 | (c >> 10));
                    c = 0xDC00 | (c & 0x3FF);
                    // And let the other char output down below
                    break;
                default:
                    // Is this good enough error message?
                    _reportInvalidInitial(c);
            }
            // Need more room?
            if (outPtr >= outEnd) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
                outEnd = outBuf.length;
            }
            // Ok, let's add char to output:
            outBuf[outPtr++] = (char) c;
        }

        _textBuffer.setCurrentLength(outPtr);
        // [dataformats-binary#823]: `TextBuffer` only validates length when
        //   finishing a segment or building a `String`/`char[]`, but not for
        //   `getTextBuffer()`, `size()` or `contentsToWriter()`, so check here
        if (!isName) {
            _streamReadConstraints.validateStringLength(_textBuffer.size());
        }
    }

    /**
     * Reads in a tight loop ASCII text until a non-ASCII char is found. If any, then it returns false to signal the
     * caller that the chunk wasn't finished. The caller will keep adding to the _outBuf at the _outPtr position to
     * finish the current text buffer segment
     */
    private final boolean _finishChunkedTextAscii() throws JacksonException
    {
        final byte[] input = _inputBuffer;
        int outPtr = _textBuffer.getCurrentSegmentSize();
        char[] outBuf = _textBuffer.getBufferWithoutReset();
        int outEnd = outBuf.length;
        while (true) {
            // Ensure we have chunk data to consume
            if (_inputPtr >= _chunkEnd) {
                if (_chunkLeft == 0) {
                    _textBuffer.setCurrentLength(outPtr);
                    return true;
                }
                _loadMoreForChunkIfNeeded();
            }

            int inSize = _chunkEnd - _inputPtr;
            int outSize = outEnd - outPtr;
            int inputPtr = _inputPtr;
            int inputPtrEnd = _inputPtr + Math.min(inSize, outSize);
            int i = 0;
            // Tight loop to copy ASCII bytes
            while (inputPtr < inputPtrEnd && i >= 0) {
                i = input[inputPtr++];
                outBuf[outPtr++] = (char) i;
            }
            _inputPtr = inputPtr;

            if (i < 0) {
                // Found a non-ascii char, correct pointers and return to the caller.
                _inputPtr -= 1;
                _textBuffer.setCurrentLength(outPtr - 1);
                return false;
            }
            // Need more room?
            if (outPtr >= outEnd) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
                outEnd = outBuf.length;
            }
        }
    }

    private final void _loadMoreForChunkIfNeeded() throws JacksonException
    {
        if (_inputPtr >= _inputEnd) { // end of buffer, but not necessarily chunk
            loadMoreGuaranteed();
            int end = _inputPtr + _chunkLeft;
            if (end <= _inputEnd) { // all within buffer
                _chunkLeft = 0;
                _chunkEnd = end;
            } else { // stretches beyond
                _chunkLeft = (end - _inputEnd);
                _chunkEnd = _inputEnd;
            }
        }
    }

    private final int _nextByte() throws JacksonException {
        int inPtr = _inputPtr;
        if (inPtr < _inputEnd) {
            int ch = _inputBuffer[inPtr];
            _inputPtr = inPtr+1;
            return ch;
        }
        loadMoreGuaranteed();
        return _inputBuffer[_inputPtr++];
    }

    // NOTE! ALWAYS called for non-first byte of multi-byte UTF-8 code point
    private final int _nextChunkedByte() throws JacksonException {
        int inPtr = _inputPtr;

        // NOTE: _chunkEnd less than or equal to _inputEnd
        if (inPtr >= _chunkEnd) {
            return _nextChunkedByte2();
        }
        int ch = _inputBuffer[inPtr];
        _inputPtr = inPtr+1;
        return ch;
    }

    // NOTE! ALWAYS called for non-first byte of multi-byte UTF-8 code point
    private final int _nextChunkedByte2() throws JacksonException
    {
        // two possibilities: either end of buffer (in which case, just load more),
        // or end of chunk

        if (_inputPtr >= _inputEnd) { // end of buffer, but not necessarily chunk
            loadMoreGuaranteed();
            if (_chunkLeft > 0) {
                int end = _inputPtr + _chunkLeft;
                if (end <= _inputEnd) { // all within buffer
                    _chunkLeft = 0;
                    _chunkEnd = end;
                } else { // stretches beyond
                    _chunkLeft = (end - _inputEnd);
                    _chunkEnd = _inputEnd;
                }
                // either way, got it now
                return _inputBuffer[_inputPtr++];
            }
        }
        int len = _decodeChunkLength(CBORConstants.MAJOR_TYPE_TEXT);
        // not actually acceptable if we got a split character
        // 29-Jun-2021, tatu: As per CBOR spec:
        // "Note that this implies that the bytes of a single UTF-8 character cannot be
        //  spread between chunks: a new chunk can only be started at a character boundary."
        // -> 0-length chunk not allowed either
        if (len <= 0) {
            _reportInvalidEOF(": chunked Text ends with partial UTF-8 character",
                    JsonToken.VALUE_STRING);
        }
        if (_inputPtr >= _inputEnd) { // Must have at least one byte to return
            loadMoreGuaranteed();
        }

        int end = _inputPtr + len;
        if (end <= _inputEnd) { // all within buffer
            _chunkLeft = 0;
            _chunkEnd = end;
        } else { // stretches beyond
            _chunkLeft = (end - _inputEnd);
            _chunkEnd = _inputEnd;
        }
        // either way, got it now
        return _inputBuffer[_inputPtr++];
    }

    /**
     * Helper called to complete reading of binary data ("byte string") in
     * case contents are needed.
     */
    @SuppressWarnings("resource")
    protected byte[] _finishBytes(int len) throws JacksonException
    {
        // Chunked?
        // First, simple: non-chunked
        if (len <= 0) {
            if (len == 0) {
                return NO_BYTES;
            }
            return _finishChunkedBytes();
        }

        StringRefList stringRefs = null;
        if (!_stringRefs.empty() &&
                shouldReferenceString(_stringRefs.peek().stringRefs.size(), len)) {
            stringRefs = _stringRefs.peek();
        }

        // Non-chunked, contiguous
        if (len > LONGEST_NON_CHUNKED_BINARY) {
            // [dataformats-binary#186]: avoid immediate allocation for longest
            byte[] b = _finishLongContiguousBytes(len);
            if (stringRefs != null) {
                stringRefs.stringRefs.add(b);
            }
            return b;
        }

        final byte[] b = new byte[len];
        final int expLen = len;
        if (_inputPtr >= _inputEnd) {
            if (!loadMore()) {
                _reportIncompleteBinaryRead(expLen, 0);
            }
        }

        int ptr = 0;
        while (true) {
            int toAdd = Math.min(len, _inputEnd - _inputPtr);
            System.arraycopy(_inputBuffer, _inputPtr, b, ptr, toAdd);
            _inputPtr += toAdd;
            ptr += toAdd;
            len -= toAdd;
            if (len <= 0) {
                if (stringRefs != null) {
                    stringRefs.stringRefs.add(b);
                }
                return b;
            }
            if (!loadMore()) {
                _reportIncompleteBinaryRead(expLen, ptr);
            }
        }
    }

    // @since 2.12
    protected byte[] _finishChunkedBytes() throws JacksonException {
        return _finishChunkedBytes(false);
    }

    /**
     * @param isName Whether content being decoded is that of an Object property
     *   name (and not a binary value): if so, {@code maxNameLength} constraint
     *   is enforced, incrementally, as chunks are encountered
     */
    private byte[] _finishChunkedBytes(boolean isName) throws JacksonException
    {
        // or, if not, chunked...
        ByteArrayBuilder bb = _getByteArrayBuilder();
        // 24-Jul-2026, tatu: [dataformats-binary#725] See `_finishChunkedText()`
        long nameBytes = 0L;
        while (true) {
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++] & 0xFF;
            if (ch == 0xFF) { // end marker
                break;
            }
            // verify that type matches
            int type = (ch >> 5);
            if (type != CBORConstants.MAJOR_TYPE_BYTES) {
                throw _constructReadException(
"Mismatched chunk in chunked content: expected %d but encountered %d",
CBORConstants.MAJOR_TYPE_BYTES, type);
            }
            int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_BYTES, ch & 0x1F);
            if (len < 0) {
                throw _constructReadException("Illegal chunked-length indicator within chunked-length value (type %d)",
                        CBORConstants.MAJOR_TYPE_BYTES);
            }
            if (isName) {
                nameBytes += len;
                _streamReadConstraints.validateNameLength(_clampToInt(nameBytes));
            }
            final int chunkLen = len;
            while (len > 0) {
                int avail = _inputEnd - _inputPtr;
                if (_inputPtr >= _inputEnd) {
                    if (!loadMore()) {
                        _reportIncompleteBinaryRead(chunkLen, chunkLen-len);
                    }
                    avail = _inputEnd - _inputPtr;
                }
                int count = Math.min(avail, len);
                bb.write(_inputBuffer, _inputPtr, count);
                _inputPtr += count;
                len -= count;
            }
        }
        return bb.toByteArray();
    }

    // @since 2.12
    protected byte[] _finishLongContiguousBytes(final int expLen) throws JacksonException
    {
        int left = expLen;

        // 04-Dec-2020, tatu: Let's NOT use recycled instance since we have much
        //   longer content and there is likely less benefit of trying to recycle
        //   segments
        try (final ByteArrayBuilder bb = new ByteArrayBuilder(LONGEST_NON_CHUNKED_BINARY >> 1)) {
            while (left > 0) {
                int avail = _inputEnd - _inputPtr;
                if (avail <= 0) {
                    if (!loadMore()) {
                        _reportIncompleteBinaryRead(expLen, expLen-left);
                    }
                    avail = _inputEnd - _inputPtr;
                }
                int count = Math.min(avail, left);
                bb.write(_inputBuffer, _inputPtr, count);
                _inputPtr += count;
                left -= count;
            }
            return bb.toByteArray();
        }
    }

    protected final JsonToken _decodePropertyName() throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            // 30-Jan-2021, tatu: To get more specific exception, won't use
            //   "loadMoreGuaranteed()" but instead:
            if (!loadMore()) {
                _eofAsNextToken();
            }
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        int type = (ch >> 5);
        int lowBits = ch & 0x1F;

        // One special case: need to consider tag as prefix first:
        while (type == 6) {
            _tagValues.add(_decodeTag(lowBits));
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _eofAsNextToken();
                    return null;
                }
            }
            ch = _inputBuffer[_inputPtr++] & 0xFF;
            type = (ch >> 5);
            lowBits = ch & 0x1F;
        }

        // Expecting a String, but may need to allow other types too
        if (type != CBORConstants.MAJOR_TYPE_TEXT) { // the usual case
            if (ch == 0xFF) {
                if (!_streamReadContext.hasExpectedLength()) {
                    _closeScope();
                    return JsonToken.END_OBJECT;
                }
                _reportUnexpectedBreak();
            }
            // offline non-String cases, as they are expected to be rare
            _decodeNonStringName(ch, _tagValues);
            return JsonToken.PROPERTY_NAME;
        }
        final int lenMarker = ch & 0x1F;
        String name;
        // 24-Jul-2026, tatu: [dataformats-binary#735] Actual byte length of the name,
        //    needed for "stringref" decision: the 5-bit marker is the length itself
        //    only for values 0 - 23. Stays negative for chunked (indefinite length)
        //    names: no separate check needed for those since every case of
        //    `shouldReferenceString()` requires a minimum length, so a negative
        //    length can never be referenced
        int nameLen = lenMarker;
        if (lenMarker <= 23) {
            // NOTE: [dataformats-binary#725] `maxNameLength` NOT enforced for
            //   these shortest (at most 23 bytes) names: enforcement is
            //   approximate, effective minimum limit being 23 bytes here (and
            //   255 bytes for the fast path of `nextFieldName(SerializableString)`)
            if (lenMarker == 0) {
                name = "";
            } else {
                if ((_inputEnd - _inputPtr) < lenMarker) {
                    _loadToHaveAtLeast(lenMarker);
                }
                if (_symbolsCanonical) {
                    name = _findDecodedFromSymbols(lenMarker);
                    if (name != null) {
                        _inputPtr += lenMarker;
                    } else {
                        name = _decodeContiguousName(lenMarker);
                        name = _addDecodedToSymbols(lenMarker, name);
                    }
                } else {
                    name = _decodeContiguousName(lenMarker);
                }
            }
        } else {
            nameLen = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_TEXT, lenMarker);
            if (nameLen < 0) {
                name = _decodeChunkedName();
            } else {
                // 24-Jul-2026, tatu: [dataformats-binary#725] Validate before
                //    decoding (or even reading) content
                _streamReadConstraints.validateNameLength(nameLen);
                name = _decodeLongerName(nameLen);
            }
        }
        if (!_stringRefs.empty() &&
                shouldReferenceString(_stringRefs.peek().stringRefs.size(), nameLen)) {
            _stringRefs.peek().stringRefs.add(name);
            _sharedString = name;
        }
        _streamReadContext.setCurrentName(name);
        return JsonToken.PROPERTY_NAME;
    }

    private final String _decodeContiguousName(final int len) throws JacksonException
    {
        // note: caller ensures we have enough bytes available
        int outPtr = 0;
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        if (outBuf.length < len) { // one minor complication
            outBuf = _textBuffer.expandCurrentSegment(len);
        }
        int inPtr = _inputPtr;
        _inputPtr += len;
        final int[] codes = UTF8_UNIT_CODES;
        final byte[] inBuf = _inputBuffer;

        // First a tight loop for ASCII
        final int end = inPtr + len;
        while (true) {
            int i = inBuf[inPtr] & 0xFF;
            int code = codes[i];
            if (code != 0) {
                break;
            }
            outBuf[outPtr++] = (char) i;
            if (++inPtr == end) {
                return _textBuffer.setCurrentAndReturn(outPtr);
            }
        }

        // But in case there's multi-byte char, use a full loop
        while (inPtr < end) {
            int i = inBuf[inPtr++] & 0xFF;
            int code = codes[i];
            if (code != 0) {
                // 05-Jul-2021, tatu: As per [dataformats-binary#289] need to
                //     be careful wrt end-of-buffer truncated codepoints
                if ((inPtr + code) > end) {
                    final int firstCharOffset = len - (end - inPtr) - 1;
                    _reportTruncatedUTF8InName(len, firstCharOffset, i, code);
                }

                switch (code) {
                // Validation same as in `_finishShortText()`
                case 1:
                    {
                        final int c2 = inBuf[inPtr++];
                        if (c2 >= -64) {
                            _reportInvalidOther(c2 & 0xFF, inPtr);
                        }
                        i = ((i & 0x1F) << 6) | (c2 & 0x3F);
                    }
                    break;
                case 2:
                    {
                        final int c2 = inBuf[inPtr];
                        final int c3 = inBuf[inPtr+1];
                        if ((c2 >= -64) || (c3 >= -64)
                                || ((i == 0xE0) && (c2 < -96)) || ((i == 0xED) && (c2 >= -96))) {
                            _reportInvalidUTF8InBuffer(inBuf, inPtr, i, 2, true);
                        }
                        inPtr += 2;
                        i = ((i & 0x0F) << 12) | ((c2 & 0x3F) << 6) | (c3 & 0x3F);
                    }
                    break;
                case 3:
                    {
                        // [dataformats-binary#860]: validate continuation bytes too
                        final int c2 = inBuf[inPtr];
                        final int c3 = inBuf[inPtr+1];
                        final int c4 = inBuf[inPtr+2];
                        if ((c2 >= -64) || (c3 >= -64) || (c4 >= -64)
                                || ((i == 0xF0) && (c2 < -112)) || ((i == 0xF4) && (c2 >= -112))) {
                            _reportInvalidUTF8InBuffer(inBuf, inPtr, i, 3, true);
                        }
                        inPtr += 3;
                        i = ((i & 0x07) << 18) | ((c2 & 0x3F) << 12)
                            | ((c3 & 0x3F) << 6) | (c4 & 0x3F);
                    }
                    // note: this is the codepoint value; need to split, too
                    i -= 0x10000;
                    outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                    i = 0xDC00 | (i & 0x3FF);
                    break;
                default: // invalid
                    throw _constructErrorAt(String.format(
                            "Invalid UTF-8 byte 0x%s in Object property name",
                            Integer.toHexString(i)), inPtr);
                }
            }
            outBuf[outPtr++] = (char) i;
        }
        return _textBuffer.setCurrentAndReturn(outPtr);
    }

    private final String _decodeLongerName(int len) throws JacksonException
    {
        // [dataformats-binary#288]: non-canonical length of 0 needs to be
        // dealt with
        if (len == 0)  {
            return "";
        }
        // Do we have enough buffered content to read?
        if ((_inputEnd - _inputPtr) < len) {
            // or if not, could we read?
            if (len >= _inputBuffer.length) {
                // If not enough space, need handling similar to chunked.
                // 24-Jul-2026, tatu: [dataformats-binary#736] `true` for "isName"
                //    since caller adds the name to "stringref" table itself
                return _finishLongText(len, true);
            }
            _loadToHaveAtLeast(len);
        }
        if (_symbolsCanonical) {
            String name = _findDecodedFromSymbols(len);
            if (name != null) {
                _inputPtr += len;
                return name;
            }
            name = _decodeContiguousName(len);
            return _addDecodedToSymbols(len, name);
        }
        return _decodeContiguousName(len);
    }

    private final String _decodeChunkedName() throws JacksonException
    {
        _finishChunkedText(true);
        return _textBuffer.contentsAsString();
    }

    /**
     * Method that handles initial token type recognition for token
     * that has to be either PROPERTY_NAME or END_OBJECT.
     */
    protected final String _decodeNonStringName(int ch, TagList tags) throws JacksonException
    {
        final int type = ((ch >> 5) & 0x7);
        String name;
        if (type == CBORConstants.MAJOR_TYPE_INT_POS) {
            name = _numberToName(ch, false, tags);
        } else if (type == CBORConstants.MAJOR_TYPE_INT_NEG) {
            name = _numberToName(ch, true, tags);
        } else if (type == CBORConstants.MAJOR_TYPE_BYTES) {
            // 08-Sep-2014, tatu: As per [Issue#5], there are codecs
            //   (f.ex. Perl module "CBOR::XS") that use Binary data...
            final int blen = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_BYTES, ch & 0x1F);
            // 24-Jul-2026, tatu: [dataformats-binary#725] Binary names bound by
            //    `maxNameLength` too: for chunked case incrementally
            final byte[] b;
            if (blen < 0) {
                b = _finishChunkedBytes(true);
            } else {
                _streamReadConstraints.validateNameLength(blen);
                b = _finishBytes(blen);
            }
            // TODO: Optimize, if this becomes commonly used & bottleneck; we have
            //  more optimized UTF-8 codecs available.
            name = new String(b, UTF8);
        } else {
            if ((ch & 0xFF) == CBORConstants.INT_BREAK) {
                _reportUnexpectedBreak();
            }
            throw _constructReadException("Unsupported major type (%d) for CBOR Objects, not (yet?) supported, only Strings",
                    type);
        }
        // 24-Jul-2026, tatu: [dataformats-binary#725] Catch-all check needed for
        //    Integer-valued names: while most are short, "stringref" (tag 25) ones
        //    resolve to a previously decoded String of any length. Length in
        //    characters, not bytes, but close enough for these rare cases
        _streamReadConstraints.validateNameLength(name.length());
        _streamReadContext.setCurrentName(name);
        return name;
    }

    /**
     * Helper method for trying to find specified encoded UTF-8 byte sequence
     * from symbol table; if successful avoids actual decoding to String.
     * <p>
     * NOTE: caller MUST ensure input buffer has enough content.
     */
    private final String _findDecodedFromSymbols(final int len) throws JacksonException
    {
        // First: maybe we already have this name decoded?
        if (len < 5) {
            int inPtr = _inputPtr;
            final byte[] inBuf = _inputBuffer;
            int q = _padQuadForNulls(inBuf[inPtr]);
            if (len > 1) {
                q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                if (len > 2) {
                    q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                    if (len > 3) {
                        q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                    }
                }
            }
            _quad1 = q;
            return _symbols.findName(q);
        }

        final byte[] inBuf = _inputBuffer;
        int inPtr = _inputPtr;

        // First quadbyte is easy
        int q1 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 9) {
            int q2 = _padQuadForNulls(inBuf[inPtr++]);
            int left = len - 5;
            if (left > 0) {
                q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                if (left > 1) {
                    q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                    if (left > 2) {
                        q2 = (q2 << 8) + (inBuf[inPtr++] & 0xFF);
                    }
                }
            }
            _quad1 = q1;
            _quad2 = q2;
            return _symbols.findName(q1, q2);
        }

        int q2 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 13) {
            int q3 = _padQuadForNulls(inBuf[inPtr++]);
            int left = len - 9;
            if (left > 0) {
                q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                if (left > 1) {
                    q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                    if (left > 2) {
                        q3 = (q3 << 8) + (inBuf[inPtr++] & 0xFF);
                    }
                }
            }
            _quad1 = q1;
            _quad2 = q2;
            _quad3 = q3;
            return _symbols.findName(q1, q2, q3);
        }
        return _findDecodedLong(len, q1, q2);
    }

    /**
     * Method for locating names longer than 8 bytes (in UTF-8)
     */
    private final String _findDecodedLong(int len, int q1, int q2) throws JacksonException
    {
        // NOTE: unlike `ParserBase._growNameDecodeBuffer()` no `maxNameLength`
        // validation here: callers have already validated `len` (and it cannot
        // exceed length of the input buffer, either)
        // first, need enough buffer to store bytes as ints:
        {
            int bufLen = (len + 3) >> 2;
            if (bufLen > _quadBuffer.length) {
                _quadBuffer = _growArrayTo(_quadBuffer, bufLen);
            }
        }
        _quadBuffer[0] = q1;
        _quadBuffer[1] = q2;

        // then decode, full quads first
        int offset = 2;
        int inPtr = _inputPtr+8;
        len -= 8;

        final byte[] inBuf = _inputBuffer;
        do {
            _quadBuffer[offset++] = _decodeQuad(inBuf, inPtr);
            inPtr += 4;
        } while ((len -= 4) > 3);
        // and then leftovers
        if (len == 0) {
            // [dataformats-binary#868]: full last quad starting with 0xFF would match
            //   padded last quad of a shorter name
            if ((_quadBuffer[offset-1] >>> 24) == 0xFF) {
                throw _invalidNameByte(0xFF);
            }
        } else {
            int q = _padQuadForNulls(inBuf[inPtr]);
            if (len > 1) {
                q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                if (len > 2) {
                    q = (q << 8) + (inBuf[++inPtr] & 0xFF);
                }
            }
            _quadBuffer[offset++] = q;
        }
        return _symbols.findName(_quadBuffer, offset);
    }

    private final String _addDecodedToSymbols(int len, String name) {
        if (len < 5) {
            return _symbols.addName(name, _quad1);
        }
        if (len < 9) {
            return _symbols.addName(name, _quad1, _quad2);
        }
        if (len < 13) {
            return _symbols.addName(name, _quad1, _quad2, _quad3);
        }
        int qlen = (len + 3) >> 2;
        return _symbols.addName(name, _quadBuffer, qlen);
    }

    private static int[] _growArrayTo(int[] arr, int minSize) {
        return Arrays.copyOf(arr, minSize+4);
    }

    // Helper for reporting accumulated (chunked) name lengths that may, for
    // bogus content, exceed `Integer.MAX_VALUE`
    // @since 2.18.10
    private final static int _clampToInt(long len) {
        return (len > Integer.MAX_VALUE) ? Integer.MAX_VALUE : (int) len;
    }

    // Helper method needed to fix [dataformats-binary#312], masking of 0x00 character
    // 19-Oct-2026, pjfanning: [dataformats-binary#868] padding uses 0xFF bytes, so a
    //   partial quad starting with 0xFF could match a shorter name in the symbol table,
    //   skipping UTF-8 validation of the name; 0xFF is never valid in UTF-8, so reject it
    private final int _padQuadForNulls(int firstByte) throws StreamReadException {
        firstByte &= 0xFF;
        if (firstByte == 0xFF) {
            throw _invalidNameByte(firstByte);
        }
        return firstByte | 0xFFFFFF00;
    }

    // [dataformats-binary#868]: same failure for invalid name bytes whether caught
    //   by symbol table lookup or by `_decodeContiguousName()` (chunked and
    //   longer-than-buffer names are decoded as text, with different message)
    private final StreamReadException _invalidNameByte(int b) {
        return _constructReadException("Invalid UTF-8 byte 0x%s in Object property name",
                Integer.toHexString(b));
    }

    /**
     * Helper method for decoding 4 bytes of an Object property name into the
     * "quad" (big-endian {@code int}) form used by {@code ByteQuadsCanonicalizer}.
     * Caller MUST have verified that 4 bytes are readable at given offset.
     *
     * @since 3.3
     */
    private final static int _decodeQuad(byte[] buffer, int offset) {
        if (_VARHANDLE_AVAILABLE) {
            return CBORVarHandleUtil.getIntBE(buffer, offset);
        }
        return ByteArrayUtil.getIntBE(buffer, offset);
    }

    /*
    /**********************************************************************
    /* Internal methods, skipping
    /**********************************************************************
     */

    /**
     * Method called to skip remainders of an incomplete token, when
     * contents themselves will not be needed any more.
     * Only called or byte array and text.
     */
    protected void _skipIncomplete() throws JacksonException
    {
        _tokenIncomplete = false;
        final int type = ((_typeByte >> 5) & 0x7);

        // Either String or byte[]
        if (type != CBORConstants.MAJOR_TYPE_TEXT
                && type != CBORConstants.MAJOR_TYPE_BYTES) {
            _throwInternal();
        }

        // [dataformats-binary#599]: If we are in a stringref namespace, we need to
        // actually read and store the string/bytes value instead of just skipping it,
        // so that later string references can find it.
        // The finish methods will determine if the value should be added to the
        // reference table based on shouldReferenceString().
        // [dataformats-binary#860]: Note that this means text is validated as UTF-8
        // here (as decoded values may be returned via later references), but not by
        // the plain skipping below, which does not decode content at all.
        // This is intentional: UTF-8 validity is checked when text is decoded, and
        // skipped values are not decoded (validating them would add a pass over
        // every skipped String).
        if (!_stringRefs.empty()) {
            if (type == CBORConstants.MAJOR_TYPE_TEXT) {
                // Need to actually read the text (which may add to stringRefs)
                _finishTextToken(_typeByte);
            } else {
                // For bytes: decode length then read (which may add to stringRefs)
                int len = _decodeExplicitLength(CBORConstants.MAJOR_TYPE_BYTES, _typeByte & 0x1F);
                _finishBytes(len);
            }
            return;
        }

        // Standard skip logic when not in stringref namespace
        final int lowBits = _typeByte & 0x1F;
        if (lowBits <= 23) {
            if (lowBits > 0) {
                _skipBytes(lowBits);
            }
            return;
        }
        switch (lowBits) {
        case 24:
            _skipBytes(_decode8Bits());
            break;
        case 25:
            _skipBytes(_decode16Bits());
            break;
        case 26:
            _skipBytesL(_decode32Bits() & 0xFFFFFFFFL);
            break;
        case 27: // seriously?
            _skipBytesL(_decode64Bits());
            break;
        case 31:
            _skipChunked(type);
            break;
        default:
            _invalidToken(_typeByte);
        }
    }

    protected void _skipChunked(int expectedType) throws JacksonException
    {
        while (true) {
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++] & 0xFF;
            if (ch == 0xFF) {
                return;
            }
            // verify that type matches
            int type = (ch >> 5);
            if (type != expectedType) {
                throw _constructReadException(
"Mismatched chunk in chunked content: expected %d but encountered %s", expectedType, type);
            }

            final int lowBits = ch & 0x1F;

            if (lowBits <= 23) {
                if (lowBits > 0) {
                    _skipBytes(lowBits);
                }
                continue;
            }
            switch (lowBits) {
            case 24:
                _skipBytes(_decode8Bits());
                break;
            case 25:
                _skipBytes(_decode16Bits());
                break;
            case 26:
                _skipBytesL(_decode32Bits() & 0xFFFFFFFFL);
                break;
            case 27: // seriously?
                _skipBytesL(_decode64Bits());
                break;
            case 31:
                throw _constructReadException(
"Invalid chunked-length indicator within chunked-length value (type %d)",
expectedType);
            default:
                _invalidToken(ch);
            }
        }
    }

    protected void _skipBytesL(long llen) throws JacksonException
    {
        if (llen < 0L) {
            throw _constructReadException(
"Corrupt content: invalid length indicator (%s) encountered during skipping, current token: %s",
Long.toUnsignedString(llen), currentToken());
        }
        while (llen > MAX_INT_L) {
            _skipBytes((int) MAX_INT_L);
            llen -= MAX_INT_L;
        }
        _skipBytes((int) llen);
    }

    protected void _skipBytes(int len) throws JacksonException
    {
        if (len < 0) {
            throw _constructReadException(
"Corrupt content: invalid length indicator (%d) encountered during skipping, current token: %s",
len, currentToken());
        }
        while (true) {
            int toAdd = Math.min(len, _inputEnd - _inputPtr);
            _inputPtr += toAdd;
            len -= toAdd;
            if (len <= 0) {
                return;
            }
            loadMoreGuaranteed();
        }
    }

    /*
    /**********************************************************************
    /* Internal methods, length/number decoding
    /**********************************************************************
     */

    private final int _decodeTag(int lowBits) throws JacksonException
    {
        if (lowBits <= 23) {
            return lowBits;
        }
        switch (lowBits - 24) {
        case 0:
            return _decode8Bits();
        case 1:
            return _decode16Bits();
        case 2:
            {
                // Unsigned 32-bit value: ones above `Integer.MAX_VALUE` are returned
                // as negative `int`s; but 0xFFFFFFFF (an invalid Tag) would be
                // confused with -1, "no tag"
                final int tag = _decode32Bits();
                if (tag == -1) {
                    throw _constructReadException("Illegal Tag value: %d", 0xFFFFFFFFL);
                }
                return tag;
            }
        case 3:
            // 16-Jan-2014, tatu: Technically legal, but nothing defined, so let's
            //   only allow for cases where encoder is being wasteful...
            long l = _decode64Bits();
            // Unsigned too: -1 means 2^64-1 (an invalid Tag), not "no tag"
            if (l < MIN_INT_L || l > MAX_INT_L || l == -1L) {
                throw _constructReadException("Illegal Tag value: %s",
                        Long.toUnsignedString(l));
            }
            return (int) l;
        }
        throw _constructReadException("Invalid low bits for Tag token: 0x%s",
                Integer.toHexString(lowBits));
    }

    /**
     * Method used to decode explicit length of a variable-length value
     * (or, for indefinite/chunked, indicate that one is not known).
     * Note that 32-bit and 64-bit lengths are unsigned, and only allowed if
     * they fit in 32-bit signed int, for now (expectation being that longer
     * values are always encoded as chunks): larger ones are rejected, since
     * negative return value means indefinite length.
     *
     * @param majorType CBOR major type of the value (only used for error messages)
     * @param lowBits Low 5 bits of the type byte (additional information)
     *
     * @return Length of the value, or -1 for indefinite length
     */
    private final int _decodeExplicitLength(int majorType, int lowBits) throws JacksonException
    {
        // common case, indefinite length; relies on marker
        if (lowBits == 31) {
            return -1;
        }
        if (lowBits <= 23) {
            return lowBits;
        }
        switch (lowBits - 24) {
        case 0:
            return _decode8Bits();
        case 1:
            return _decode16Bits();
        case 2:
            {
                // Unsigned 32-bit value: must not let lengths above `Integer.MAX_VALUE`
                // wrap to negative, as callers take that to mean indefinite length
                final int len = _decode32Bits();
                if (len < 0) {
                    throw _constructReadException("Illegal length for %s: %d",
                            _majorTypeDesc(majorType), len & 0xFFFFFFFFL);
                }
                return len;
            }
        case 3:
            long l = _decode64Bits();
            if (l < 0 || l > MAX_INT_L) {
                throw _constructReadException("Illegal length for %s: %s",
                        _majorTypeDesc(majorType), Long.toUnsignedString(l));
            }
            return (int) l;
        }
        throw _constructReadException(
                "Invalid 5-bit length indicator for %s: 0x%02X; only 0x00-0x17, 0x1F allowed",
                _majorTypeDesc(majorType), lowBits);
    }

    // Description of CBOR major type for error messages
    private static String _majorTypeDesc(int majorType) {
        switch (majorType) {
        case CBORConstants.MAJOR_TYPE_BYTES:
            return "CBOR Byte String";
        case CBORConstants.MAJOR_TYPE_TEXT:
            return "CBOR Text String";
        case CBORConstants.MAJOR_TYPE_ARRAY:
            return "CBOR Array";
        case CBORConstants.MAJOR_TYPE_OBJECT:
            return "CBOR Map";
        }
        return "CBOR major type "+majorType;
    }

    private int _decodeChunkLength(int expType) throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        int ch = (int) _inputBuffer[_inputPtr++] & 0xFF;
        if (ch == CBORConstants.INT_BREAK) {
            return -1;
        }
        int type = (ch >> 5);
        if (type != expType) {
            throw _constructReadException(String.format(
"Mismatched chunk in chunked content: expected major type %d but encountered %d (byte 0x%02X)",
expType, type, ch));
        }
        int len = _decodeExplicitLength(expType, ch & 0x1F);
        if (len < 0) {
            throw _constructReadException(
"Illegal chunked-length indicator within chunked-length value (major type %d)", expType);
        }
        return len;
    }

    private float _decodeHalfSizeFloat() throws JacksonException
    {
        int i16 = _decode16Bits() & 0xFFFF;

        boolean neg = (i16 >> 15) != 0;
        int e = (i16 >> 10) & 0x1F;
        int f = i16 & 0x03FF;

        if (e == 0) {
            float result = (float) (MATH_POW_2_NEG14 * (f / MATH_POW_2_10));
            return neg ? -result : result;
        }
        if (e == 0x1F) {
            if (f != 0) return Float.NaN;
            return neg ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY;
        }
        float result = (float) (Math.pow(2, e - 15) * (1 + f / MATH_POW_2_10));
        return neg ? -result : result;
    }

    private final int _decode8Bits() throws JacksonException {
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        return _inputBuffer[_inputPtr++] & 0xFF;
    }

    private final int _decode16Bits() throws JacksonException {
        int ptr = _inputPtr;
        if ((ptr + 1) >= _inputEnd) {
            return _slow16();
        }
        final byte[] b = _inputBuffer;
        int v = ((b[ptr] & 0xFF) << 8) + (b[ptr+1] & 0xFF);
        _inputPtr = ptr+2;
        return v;
    }

    private final int _slow16() throws JacksonException {
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        int v = (_inputBuffer[_inputPtr++] & 0xFF);
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        return (v << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
    }

    private final int _decode32Bits() throws JacksonException {
        int ptr = _inputPtr;
        if ((ptr + 3) >= _inputEnd) {
            return _slow32();
        }
        final byte[] b = _inputBuffer;
        final int v;
        if (_VARHANDLE_AVAILABLE) {
            v = CBORVarHandleUtil.getIntBE(b, ptr);
        } else {
            v = ByteArrayUtil.getIntBE(b, ptr);
        }
        _inputPtr = ptr + 4;
        return v;
    }

    private final int _slow32() throws JacksonException {
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        int v = _inputBuffer[_inputPtr++]; // sign will disappear anyway
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        v = (v << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        v = (v << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        return (v << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
    }

    private final long _decode64Bits() throws JacksonException {
        int ptr = _inputPtr;
        if ((ptr + 7) >= _inputEnd) {
            return _slow64();
        }
        final byte[] b = _inputBuffer;
        final long l;
        if (_VARHANDLE_AVAILABLE) {
            l = CBORVarHandleUtil.getLongBE(b, ptr);
        } else {
            l = ByteArrayUtil.getLongBE(b, ptr);
        }
        _inputPtr = ptr + 8;
        return l;
    }

    private final long _slow64() throws JacksonException {
        return _long(_decode32Bits(), _decode32Bits());
    }

    private final static long _long(int i1, int i2)
    {
        long l1 = i1;
        long l2 = i2;
        l2 = (l2 << 32) >>> 32;
        return (l1 << 32) + l2;
    }

    /**
     * Helper method to encapsulate details of handling of mysterious `undefined` value
     * that is allowed to be used as something encoder could not handle (as per spec),
     * whatever the heck that should be.
     */
    protected JsonToken _decodeUndefinedValue() {
        if (CBORReadFeature.READ_UNDEFINED_AS_EMBEDDED_OBJECT.enabledIn(_formatFeatures)) {
            _binaryValue = null; // should be clear but just in case
            return JsonToken.VALUE_EMBEDDED_OBJECT;
        }
        return JsonToken.VALUE_NULL;
    }

    /**
     * Helper method that deals with details of decoding unallocated "simple values"
     * and exposing them as expected token.
     * <p>
     * Starting with Jackson 2.20, this behavior can be changed by enabling the
     * {@link CBORReadFeature#READ_SIMPLE_VALUE_AS_EMBEDDED_OBJECT}
     * feature, in which case simple values are returned as {@link JsonToken#VALUE_EMBEDDED_OBJECT} with an
     * embedded {@link CBORSimpleValue} instance.
     */
    public JsonToken _decodeSimpleValue(int lowBits, int ch) throws JacksonException {
        if (lowBits > 24) {
            _invalidToken(ch);
        }
        final boolean simpleAsEmbedded = CBORReadFeature.READ_SIMPLE_VALUE_AS_EMBEDDED_OBJECT.enabledIn(_formatFeatures);
        if (lowBits < 24) {
            if (simpleAsEmbedded) {
                _simpleValue = new CBORSimpleValue(lowBits);
            } else {
                _numberInt = lowBits;
            }
        } else { // need another byte
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }

            // As per CBOR spec, values below 32 not allowed to avoid
            // confusion (as well as guarantee uniqueness of encoding)
            int value = _inputBuffer[_inputPtr++] & 0xFF;
            if (value < 32) {
                throw _constructReadException("Invalid second byte for simple value: 0x"
                        +Integer.toHexString(value)+" (only values 0x20 - 0xFF allowed)");
            }

            if (simpleAsEmbedded) {
                _simpleValue = new CBORSimpleValue(value);
            } else {
                _numberInt = value;
            }
        }

        if (simpleAsEmbedded) {
            return JsonToken.VALUE_EMBEDDED_OBJECT;
        }

        _numTypesValid = NR_INT;
        return JsonToken.VALUE_NUMBER_INT;
    }

    /*
    /**********************************************************************
    /* Internal methods, UTF8 decoding
    /**********************************************************************
     */

    /*
    private final int X_decodeUTF8_2(int c) throws JacksonException {
        int d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        return ((c & 0x1F) << 6) | (d & 0x3F);
    }
    */

    private final int _decodeUTF8_3(int c1, boolean isName) throws JacksonException
    {
        c1 &= 0x0F;
        int d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        int c = (c1 << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8_3(c, _inputPtr, isName);
        return c;
    }

    private final int _decodeChunkedUTF8_3(int c1, boolean isName) throws JacksonException
    {
        c1 &= 0x0F;
        int d = _nextChunkedByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        int c = (c1 << 6) | (d & 0x3F);
        d = _nextChunkedByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8_3(c, _inputPtr, isName);
        return c;
    }

    /**
     * @return Character value <b>minus 0x10000</c>; this so that caller
     *    can readily expand it to actual surrogates
     */
    private final int _decodeUTF8_4(int c, boolean isName) throws JacksonException
    {
        int d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = ((c & 0x07) << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8_4(c, _inputPtr, isName);
        return c - 0x10000;
    }

    private final int _decodeChunkedUTF8_4(int c, boolean isName) throws JacksonException
    {
        int d = _nextChunkedByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = ((c & 0x07) << 6) | (d & 0x3F);
        d = _nextChunkedByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        d = _nextChunkedByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8_4(c, _inputPtr, isName);
        return c - 0x10000;
    }

    /*
    /**********************************************************************
    /* Low-level reading, other
    /**********************************************************************
     */

    protected boolean loadMore() throws JacksonException
    {
        if (_inputStream != null) {
            _currInputProcessed += _inputEnd;
            _streamReadConstraints.validateDocumentLength(_currInputProcessed);

            final int toRead = _inputBuffer.length;
            int count;
            try {
                count = _inputStream.read(_inputBuffer, 0, toRead);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (count > 0) {
                _inputPtr = 0;
                _inputEnd = count;
                return true;
            }
            // End of input
            _closeInput();
            // Should never return 0, so let's fail
            if (count == 0) {
                _reportBadInputStream(toRead);
            }
        }
        return false;
    }

    protected void loadMoreGuaranteed() throws JacksonException {
        if (!loadMore()) { _reportInvalidEOF(); }
    }

    /**
     * Helper method that will try to load at least specified number bytes in
     * input buffer, possible moving existing data around if necessary
     */
    protected final void _loadToHaveAtLeast(int minAvailable) throws JacksonException
    {
        // No input stream, no leading (either we are closed, or have non-stream input source)
        if (_inputStream == null) {
            throw _constructReadException("Needed to read "+minAvailable+" bytes, reached end-of-input");
        }
        // Need to move remaining data in front?
        int amount = _inputEnd - _inputPtr;
        if (amount > 0 && _inputPtr > 0) {
            //_currInputRowStart -= _inputPtr;
            System.arraycopy(_inputBuffer, _inputPtr, _inputBuffer, 0, amount);
            _inputEnd = amount;
        } else {
            _inputEnd = 0;
        }
        // Needs to be done here, as per [dataformats-binary#178]
        _currInputProcessed += _inputPtr;
        _streamReadConstraints.validateDocumentLength(_currInputProcessed);
        _inputPtr = 0;
        while (_inputEnd < minAvailable) {
            int count;
            final int toRead = _inputBuffer.length - _inputEnd;
            try {
                count = _inputStream.read(_inputBuffer, _inputEnd, toRead);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (count < 1) {
                // End of input
                _closeInput();
                // Should never return 0, so let's fail
                if (count == 0) {
                    _reportBadInputStream(toRead);
                }
                throw _constructReadException("Needed to read "+minAvailable+" bytes, missed "+minAvailable+" before end-of-input");
            }
            _inputEnd += count;
        }
    }

    // @since 2.12.2
    protected final boolean _tryToLoadToHaveAtLeast(int minAvailable) throws JacksonException
    {
        // No input stream, no leading (either we are closed, or have non-stream input source)
        if (_inputStream == null) {
            return false;
        }
        // The code below assumes this is true, so we check it here.
        if (_inputBuffer.length < minAvailable)  {
            return false;
        }
        // Need to move remaining data in front?
        int amount = _inputEnd - _inputPtr;
        if (amount > 0 && _inputPtr > 0) {
            //_currInputRowStart -= _inputPtr;
            System.arraycopy(_inputBuffer, _inputPtr, _inputBuffer, 0, amount);
            _inputEnd = amount;
        } else {
            _inputEnd = 0;
        }
        // Needs to be done here, as per [dataformats-binary#178]
        _currInputProcessed += _inputPtr;
        _streamReadConstraints.validateDocumentLength(_currInputProcessed);
        _inputPtr = 0;
        while (_inputEnd < minAvailable) {
            int count;
            try {
                count = _inputStream.read(_inputBuffer, _inputEnd, _inputBuffer.length - _inputEnd);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (count < 1) {
                // End of input; not ideal but we'll accept it here
                _closeInput();
                return false;
            }
            _inputEnd += count;
        }
        return true;
    }

    @Override
    protected void _handleEOF() throws StreamReadException {
        if (_streamReadContext.inRoot()) {
            return;
        }
        // Ok; end-marker or fixed-length Array/Object?
        final TokenStreamLocation loc = _streamReadContext.startLocation(_ioContext.contentReference());
        final String startLocDesc = (loc == null) ? "[N/A]" : loc.sourceDescription();
        if (_streamReadContext.hasExpectedLength()) { // specific length
            final int expMore = _streamReadContext.getRemainingExpectedLength();
            if (_streamReadContext.inArray()) {
                _reportInvalidEOF(String.format(
                        " in Array value: expected %d more elements (start token at %s)",
                        expMore, startLocDesc),
                        null);
            } else {
                _reportInvalidEOF(String.format(
                        " in Object value: expected %d more properties (start token at %s)",
                        expMore, startLocDesc),
                        null);
            }
        } else {
            if (_streamReadContext.inArray()) {
                _reportInvalidEOF(String.format(
                        " in Array value: expected an element or close marker (0xFF) (start token at %s)",
                        startLocDesc),
                        null);
            } else {
                _reportInvalidEOF(String.format(
                        " in Object value: expected a property or close marker (0xFF) (start token at %s)",
                        startLocDesc),
                        null);
            }
        }
    }

    /*
    /**********************************************************************
    /* Internal methods, error handling, reporting
    /**********************************************************************
     */

    protected JsonToken _eofAsNextToken() throws JacksonException {
        // NOTE: here we can and should close input, release buffers, since
        // this is "hard" EOF, not a boundary imposed by header token.
        _tagValues.clear();
        close();
        // 30-Jan-2021, tatu: But also MUST verify that end-of-content is actually
        //   allowed (see [dataformats-binary#240] for example)
        _handleEOF();
        return _updateTokenToNull();
    }

    /*
    /**********************************************************************
    /* Internal methods, error handling, reporting
    /**********************************************************************
     */

    protected void _invalidToken(int ch) throws StreamReadException {
        ch &= 0xFF;
        if (ch == 0xFF) {
            throw _constructReadException("Mismatched BREAK byte (0xFF): encountered where value expected");
        }
        throw _constructReadException("Invalid CBOR value token (first byte): 0x"+Integer.toHexString(ch));
    }

    protected void _reportUnexpectedBreak() throws StreamReadException {
        if (_streamReadContext.inRoot()) {
            throw _constructReadException("Unexpected Break (0xFF) token in Root context");
        }
        throw _constructReadException("Unexpected Break (0xFF) token in definite length ("
                +_streamReadContext.getExpectedLength()+") "
                +(_streamReadContext.inObject() ? "Object" : "Array" ));
    }

    protected void _reportInvalidInitial(int mask) throws StreamReadException {
        _reportError("Invalid UTF-8 start byte 0x"+Integer.toHexString(mask));
    }

    protected void _reportInvalidOther(int mask) throws StreamReadException {
        _reportError("Invalid UTF-8 middle byte 0x"+Integer.toHexString(mask));
    }

    protected void _reportInvalidOther(int mask, int ptr) throws StreamReadException {
        throw _constructErrorAt("Invalid UTF-8 middle byte 0x"+Integer.toHexString(mask), ptr);
    }

    private void _reportInvalidInitial(int mask, int ptr) throws StreamReadException {
        throw _constructErrorAt("Invalid UTF-8 start byte 0x"+Integer.toHexString(mask), ptr);
    }

    // [dataformats-binary#860]: Error located at given input offset, but without
    //   moving `_inputPtr`: in-buffer decoders have already advanced it past the
    //   whole String, so that parsing can continue with the following token
    //   (rewinding would resume parsing from within String contents)
    private StreamReadException _constructErrorAt(String msg, int ptr) {
        final long offset = _currInputProcessed + ptr;
        return new StreamReadException(this, msg,
                new TokenStreamLocation(_ioContext.contentReference(),
                        offset, -1, -1, (int) offset));
    }

    // Called when in-buffer validation of a 3- or 4-byte sequence failed: re-checks
    // it the same way as `_finishLongText()` to report the first problem, with
    // same message and location. `ptr` is the offset of first continuation byte.
    // Never returns normally.
    private void _reportInvalidUTF8InBuffer(byte[] buf, int ptr, int c, int needed,
            boolean isName)
        throws StreamReadException
    {
        // Mask lead byte: 0x0F for 3-byte, 0x07 for 4-byte
        c &= (0x3F >> needed);
        for (int i = 0; i < needed; ++i) {
            final int d = buf[ptr++];
            if ((d & 0xC0) != 0x080) {
                _reportInvalidOther(d & 0xFF, ptr);
            }
            c = (c << 6) | (d & 0x3F);
        }
        if (needed == 2) {
            _verifyUTF8_3(c, ptr, isName);
        } else {
            _verifyUTF8_4(c, ptr, isName);
        }
        // Should never get here: fast and slow path checks disagree
        throw new IllegalStateException(String.format(
"Internal error: UTF-8 sequence of %d bytes reported as invalid, but no problem found (code point 0x%x)",
                needed+1, c));
    }

    // [dataformats-binary#860]: Decoded code point must use the shortest form,
    //   must not be a surrogate and must be at most U+10FFFF (RFC 3629).
    //   `ptr` is the input offset just past the sequence, for error location.
    //   Checks are kept minimal (called per non-ASCII char); each failing check
    //   names its own problem, and messages are only built on failure.
    //   No check needed for 2-byte sequences: overlong lead bytes 0xC0/0xC1
    //   are rejected via `UTF8_UNIT_CODES`.
    private void _verifyUTF8_3(int ch, int ptr, boolean isName) throws StreamReadException
    {
        if (ch < 0x800) {
            _reportOverlongUTF8(ch, 3, ptr, isName);
        }
        if ((ch & 0xF800) == 0xD800) {
            _reportInvalidUTF8("Illegal surrogate character 0x"+Integer.toHexString(ch),
                    ptr, isName);
        }
    }

    private void _verifyUTF8_4(int ch, int ptr, boolean isName) throws StreamReadException
    {
        if (ch < 0x10000) {
            _reportOverlongUTF8(ch, 4, ptr, isName);
        }
        if (ch > Character.MAX_CODE_POINT) {
            _reportInvalidUTF8("code point 0x"+Integer.toHexString(ch)+" beyond U+10FFFF",
                    ptr, isName);
        }
    }

    private void _reportOverlongUTF8(int ch, int byteCount, int ptr, boolean isName)
        throws StreamReadException
    {
        _reportInvalidUTF8("overlong "+byteCount+"-byte encoding of 0x"+Integer.toHexString(ch),
                ptr, isName);
    }

    private void _reportInvalidUTF8(String problem, int ptr, boolean isName)
        throws StreamReadException
    {
        throw _constructErrorAt(isName ? ("Invalid UTF-8 in Object property name: "+problem)
                : ("Invalid UTF-8: "+problem), ptr);
    }

    protected void _reportIncompleteBinaryRead(int expLen, int actLen) throws StreamReadException
    {
        _reportInvalidEOF(String.format(" for Binary value: expected %d bytes, only found %d",
                expLen, actLen), _currToken);
    }

    // @since 2.18.1
    private String _reportTruncatedUTF8InString(int strLenBytes, int truncatedCharOffset,
            int firstUTFByteValue, int bytesExpected)
        throws JacksonException
    {
        throw _constructReadException(String.format(
"Truncated UTF-8 character in Unicode String value (%d bytes): "
+"byte 0x%02X at offset #%d indicated %d more bytes needed",
strLenBytes, firstUTFByteValue, truncatedCharOffset, bytesExpected));
    }

    // @since 2.13
    private String _reportTruncatedUTF8InName(int strLenBytes, int truncatedCharOffset,
            int firstUTFByteValue, int bytesExpected)
        throws JacksonException
    {
        throw _constructReadException(String.format(
"Truncated UTF-8 character in Map key (%d bytes): "
+"byte 0x%02X at offset #%d indicated %d more bytes needed",
strLenBytes, firstUTFByteValue, truncatedCharOffset, bytesExpected));
    }

    /*
    /**********************************************************************
    /* Internal methods, other
    /**********************************************************************
     */

    private final static BigInteger BIT_63 = BigInteger.ONE.shiftLeft(63);

    protected final BigInteger _bigPositive(long l) {
        BigInteger biggie = BigInteger.valueOf((l << 1) >>> 1);
        return biggie.or(BIT_63);
    }

    protected final BigInteger _bigNegative(long l) {
        // 03-Dec-2017, tatu: [dataformats-binary#124] Careful with overflow
        BigInteger unsignedBase = _bigPositive(l);
        return unsignedBase.negate().subtract(BigInteger.ONE);
    }

    protected void createChildArrayContext(final int len) throws JacksonException {
        _streamReadContext = _streamReadContext.createChildArrayContext(len);
        _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
    }

    protected void createChildObjectContext(final int len) throws JacksonException {
        _streamReadContext = _streamReadContext.createChildObjectContext(len);
        _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
    }

    // [dataformats-binary#882]: closing an Object or Array must always pop
    // String-ref nesting along with read context, so do both in one place
    private void _closeScope() {
        _stringRefs.pop();
        _streamReadContext = _streamReadContext.getParent();
    }

    // @since 2.20
    protected void _clearRetainedValues() {
        _numTypesValid = NR_UNKNOWN;
        _binaryValue = null;
        _simpleValue = null;
    }
}
