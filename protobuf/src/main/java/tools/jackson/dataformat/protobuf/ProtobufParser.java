package tools.jackson.dataformat.protobuf;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;

import tools.jackson.core.*;
import tools.jackson.core.base.ParserMinimalBase;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.io.NumberInput;
import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.*;

import tools.jackson.dataformat.protobuf.schema.*;

public class ProtobufParser extends ParserMinimalBase
{
    /**
     * Whether VarHandles are usable on this runtime; probed once at class load.
     * Being {@code static final} lets the branches in {@link #_decode32Bits()}
     * and {@link #_decode64Bits()} fold away at JIT time.
     *
     * @since 3.3
     */
    private static final boolean _VARHANDLE_AVAILABLE = _checkVarHandleAvailable();

    private static boolean _checkVarHandleAvailable() {
        // NOTE: this call is what first loads `ProtobufVarHandleUtil`, and that
        // class names `VarHandle` in its field/method signatures. On a runtime
        // without `java.lang.invoke.VarHandle` (some Android builds) loading it
        // raises `NoClassDefFoundError` -- an Error, not an Exception -- so
        // `Throwable` is what has to be caught here.
        try {
            return ProtobufVarHandleUtil.isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    // State constants

    // State right after parser created; may start root Object
    private final static int STATE_INITIAL = 0;

    // State in which we expect another root-object entry key
    private final static int STATE_ROOT_KEY = 1;

    // State after STATE_ROOT_KEY, when we are about to get a value
    // (scalar or structured)
    private final static int STATE_ROOT_VALUE = 2;

    // Similar to root-key state, but for nested messages
    private final static int STATE_NESTED_KEY = 3;

    private final static int STATE_NESTED_VALUE = 4;

    // State in which an unpacked array is starting
    private final static int STATE_ARRAY_START = 5;

    private final static int STATE_ARRAY_START_PACKED = 6;

    // first array of unpacked array
    private final static int STATE_ARRAY_VALUE_FIRST = 7;

    // other values of an unpacked array
    private final static int STATE_ARRAY_VALUE_OTHER = 8;

    private final static int STATE_ARRAY_VALUE_PACKED = 9;

    private final static int STATE_ARRAY_END = 10;

    // state in which the final END_OBJECT is to be returned
    private final static int STATE_MESSAGE_END = 11;

    // State after either reaching end-of-input, or getting explicitly closed
    private final static int STATE_CLOSED = 12;

    // State after returning END_OBJECT for root level, before closing
    // (added for issue #598 to separate END_OBJECT return from close())
    //
    // @since 3.1
    private final static int STATE_ROOT_END = 13;

    // [dataformats-binary#712] `map<K,V>` states: a map surfaces as a JSON Object whose
    // members are the map entries (each entry a length-delimited key/value sub-message).

    // About to start a map (its field tag already consumed): emit START_OBJECT
    private final static int STATE_MAP_START = 14;

    // About to open the first entry (map field tag already consumed)
    private final static int STATE_MAP_ENTRY_FIRST = 15;

    // Between entries: read the next tag (another entry, or end of map)
    private final static int STATE_MAP_ENTRY_OTHER = 16;

    // Entry key has been surfaced (FIELD_NAME); read the entry value next
    private final static int STATE_MAP_VALUE = 17;

    // Entry value has been surfaced: drain whatever remains of the entry, then pop it
    // and resume iterating entries. Draining is deferred to this state (rather than done
    // as the value is read) because length-prefixed values are skipped lazily, so the
    // input pointer only reaches the value's end on the following `nextToken()`.
    private final static int STATE_MAP_ENTRY_END = 18;

    // UTF-8 decoding info: "byte length - 1" of sequence by lead byte; -1 for
    //   invalid bytes, 0 for single-byte, 1 for 2-byte, 2 for 3-byte and
    //   3 for 4-byte sequences.
    // [dataformats-binary#863]: lead bytes 0xC0/0xC1 (only produce overlong forms)
    //   and 0xF5 - 0xF7 (only produce > U+10FFFF) also marked invalid
    private final static int[] UTF8_UNIT_CODES;
    static {
        final int[] table = new int[256];
        for (int c = 128; c < 256; ++c) {
            int code;
            if (c >= 0xC2 && c <= 0xDF) { // 2 bytes (0x0080 - 0x07FF)
                code = 1;
            } else if ((c & 0xF0) == 0xE0) { // 3 bytes (0x0800 - 0xFFFF)
                code = 2;
            } else if (c >= 0xF0 && c <= 0xF4) { // 4 bytes (0x10000 - 0x10FFFF)
                code = 3;
            } else {
                code = -1;
            }
            table[c] = code;
        }
        UTF8_UNIT_CODES = table;
    }

    protected final static JacksonFeatureSet<StreamReadCapability> PROTOBUF_READ_CAPABILITIES
        = DEFAULT_READ_CAPABILITIES.with(StreamReadCapability.EXACT_FLOATS);

    /*
    /**********************************************************************
    /* Configuration
    /**********************************************************************
     */

    protected ProtobufSchema _schema;

    /*
    /**********************************************************************
    /* Current input data
    /**********************************************************************
     */

    // Note: type of actual buffer depends on sub-class, can't include

    /**
     * Pointer to next available character in buffer
     */
    protected int _inputPtr = 0;

    /**
     * Index of character after last available one in the buffer.
     */
    protected int _inputEnd = 0;

    /*
    /**********************************************************************
    /* Current input location information
    /**********************************************************************
     */

    /**
     * Number of characters/bytes that were contained in previous blocks
     * (blocks that were already processed prior to the current buffer).
     */
    protected long _currInputProcessed = 0L;

    /*
    /**********************************************************************
    /* Information about starting location of event
    /* parser is pointing to; updated on-demand
    /**********************************************************************
     */

    // // // Location info at point when current token was started

    /**
     * Total number of bytes/characters read before start of current token.
     * For big (gigabyte-sized) sizes are possible, needs to be long,
     * unlike pointers and sizes related to in-memory buffers.
     */
    protected long _tokenInputTotal = 0;

    /**
     * Input row on which current token starts, 1-based
     */
    protected int _tokenInputRow = 1;

    /**
     * Column on input row that current token starts; 0-based (although
     * in the end it'll be converted to 1-based)
     */
    protected int _tokenInputCol = 0;

    /*
    /**********************************************************************
    /* Parsing state
    /**********************************************************************
     */

    /**
     * Information about parser context, context in which
     * the next token is to be parsed (root, array, object).
     */
    protected ProtobufReadContext _streamReadContext;

    /**
     * Buffer that contains contents of String values, including
     * field names if necessary (name split across boundary,
     * contains escape sequence, or access needed to char array)
     */
    protected final TextBuffer _textBuffer;

    /**
     * Temporary buffer that is needed if field name is accessed
     * using {@link #getTextCharacters} method (instead of String
     * returning alternatives)
     */
    protected char[] _nameCopyBuffer = null;

    /**
     * Flag set to indicate whether the field name is available
     * from the name copy buffer or not (in addition to its String
     * representation  being available via read context)
     */
    protected boolean _nameCopied = false;

    /**
     * ByteArrayBuilder is needed if 'getBinaryValue' is called. If so,
     * we better reuse it for remainder of content.
     */
    protected ByteArrayBuilder _byteArrayBuilder = null;

    /**
     * We will hold on to decoded binary data, for duration of
     * current event, so that multiple calls to
     * {@link #getBinaryValue} will not need to decode data more
     * than once.
     */
    protected byte[] _binaryValue;

    /*
    /**********************************************************************
    /* Input source config, state (from ex StreamBasedParserBase)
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
     * Flag that indicates whether the input buffer is recycable (and
     * needs to be returned to recycler once we are done) or not.
     *<p>
     * If it is not, it also means that parser can NOT modify underlying
     * buffer.
     */
    protected boolean _bufferRecyclable;

    /*
    /**********************************************************************
    /* Additional parsing state
    /**********************************************************************
     */

    /**
     * The innermost Object type ("message" in proto lingo) we are handling.
     */
    protected ProtobufMessage _currentMessage;

    protected ProtobufField _currentField;

    /**
     * Flag that indicates that the current token has not yet
     * been fully processed, and needs to be finished for
     * some access (or skipped to obtain the next token)
     */
    protected boolean _tokenIncomplete = false;

    /**
     * Current state of the parser.
     */
    protected int _state = STATE_INITIAL;

    protected int _nextTag;

    /**
     * For {@code map<K,V>} decoding: when a map entry's {@code value} (tag 2) tag has
     * been read while scanning for the (possibly absent) {@code key} (tag 1), it is
     * stashed here to be consumed by the value read that follows. {@code 0} means none
     * (tag 0 is not a valid field tag).
     *
     * @since 2.21.6 [dataformats-binary#712]
     */
    protected int _mapValueTag;

    /**
     * Length of the value that parser points to, for scalar values that use length
     * prefixes (Strings, binary data).
     */
    protected int _decodedLength;

    protected int _currentEndOffset = Integer.MAX_VALUE;

    /*
    /**********************************************************************
    /* Numeric conversions
    /**********************************************************************
     */

    /**
     * Bitfield that indicates which numeric representations
     * have been calculated for the current type
     */
    protected int _numTypesValid = 0;

    // First primitives

    protected int _numberInt;
    protected float _numberFloat;

    protected long _numberLong;
    protected double _numberDouble;

    // And then object types

    protected BigInteger _numberBigInt;
    protected BigDecimal _numberBigDecimal;

    /**
     * Bitfield that indicates which Protobuf-specific
     * {@link ProtobufReadFeature}s are enabled.
     *
     * @since 3.3
     */
    protected final int _formatFeatures;

    /*
    /**********************************************************************
    /* Life-cycle
    /**********************************************************************
     */

    /**
     * @deprecated Since 3.3 use the variant that also takes {@code formatFeatures}
     */
    @Deprecated // since 3.3
    public ProtobufParser(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, ProtobufSchema schema,
            InputStream in, byte[] inputBuffer, int start, int end,
            boolean bufferRecyclable)
    {
        this(readCtxt, ioCtxt, parserFeatures, ProtobufFactory.DEFAULT_PROTOBUF_PARSER_FEATURE_FLAGS,
                schema, in, inputBuffer, start, end, bufferRecyclable);
    }

    /**
     * @since 3.3
     */
    public ProtobufParser(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int formatFeatures, ProtobufSchema schema,
            InputStream in, byte[] inputBuffer, int start, int end,
            boolean bufferRecyclable)
    {
        super(readCtxt, ioCtxt, parserFeatures);

        _formatFeatures = formatFeatures;
        _inputStream = in;
        _inputBuffer = inputBuffer;
        _inputPtr = start;
        _inputEnd = end;
        _bufferRecyclable = bufferRecyclable;
        _textBuffer = ioCtxt.constructReadConstrainedTextBuffer();
        _streamReadContext = ProtobufReadContext.createRootContext();

        _tokenInputRow = -1;
        _tokenInputCol = -1;

        setSchema(schema);
    }

    public void setSchema(ProtobufSchema schema)
    {
        if (_schema == schema) {
            return;
        }
        if (_state != STATE_INITIAL) {
            throw new IllegalStateException("Can not change Schema after parsing has started");
        }
        _schema = schema;
        // start with temporary root...
//        _currentContext = _rootContext = ProtobufReadContext.createRootContext(this, schema);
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
    /* Capability, config introspection
    /**********************************************************************
     */

    @Override
    public JacksonFeatureSet<StreamReadCapability> streamReadCapabilities() {
        return PROTOBUF_READ_CAPABILITIES;
    }

    // @since 3.2
    // Protobuf property names are interned via InternCache at schema construction
    @Override
    public boolean willInternPropertyNames() {
        return true;
    }

    /*
    /**********************************************************************
    /* Abstract impls, overrides: input handling
    /**********************************************************************
     */

    @Override
    public void close()
    {
        super.close();
        _state = STATE_CLOSED;
        // no more input to skip unread value from
        _tokenIncomplete = false;
        // 17-Jan-2024, tatu: Most code paths won't update context so:
        if (!_streamReadContext.inRoot()) {
            _streamReadContext = _streamReadContext.getParent();
        }
        _streamReadContext.setCurrentName(null);
    }
    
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
    protected void _closeInput() throws JacksonException {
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
    
    @Override
    public Object streamReadInputSource() {
        return _inputStream;
    }

    /*
    /**********************************************************************
    /* Abstract impls, overrides: location
    /**********************************************************************
     */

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
            ProtobufReadContext parent = _streamReadContext.getParent();
            if (parent == null) { // should we error out or... ?
                return null;
            }
            return parent.currentName();
        }
        return _streamReadContext.currentName();
    }

    @Override
    public ProtobufReadContext streamReadContext() {
        return _streamReadContext;
    }

    @Override
    public void assignCurrentValue(Object v) {
        _streamReadContext.assignCurrentValue(v);
    }

    @Override
    public Object currentValue() {
        return _streamReadContext.currentValue();
    }

    /*
    /**********************************************************************
    /* Overridden methods, other
    /**********************************************************************
     */

    @Override
    public ProtobufSchema getSchema() {
        return _schema;
    }

    @Override
    public boolean hasStringCharacters()
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            return _textBuffer.hasTextAsCharacters();
        }
        if (_currToken == JsonToken.PROPERTY_NAME) {
            return _nameCopied;
        }
        return false;
    }

    @Override
    protected void _releaseBuffers()
    {
         if (_bufferRecyclable) {
             byte[] buf = _inputBuffer;
             if (buf != null) {
                 _inputBuffer = null;
                 _ioContext.releaseReadIOBuffer(buf);
             }
         }
         _textBuffer.releaseBuffers();
         char[] buf = _nameCopyBuffer;
         if (buf != null) {
             _nameCopyBuffer = null;
             _ioContext.releaseNameCopyBuffer(buf);
         }
    }

    /*
    /**********************************************************************
    /* JsonParser impl
    /**********************************************************************
     */

    /*
    @Override
    public JsonToken nextToken() throws JacksonException
    {
        System.out.println("nextToken(): state="+_state+", ptr="+_inputPtr);
        JsonToken t = nextTokenX();
        if (t == JsonToken.PROPERTY_NAME) {
            System.out.print(" Name: "+currentName());
        } else if (t == JsonToken.VALUE_NUMBER_INT) {
            System.out.print(" Int: "+getIntValue());
        } else if (t == JsonToken.VALUE_STRING) {
            System.out.print(" String: '"+getString()+"'");
        } else {
            System.out.print(" Next: "+t);
        }
        System.out.println(" (state now: "+_state+", ptr "+_inputPtr+")");
        return t;
    }

    public JsonToken nextTokenX() throws JacksonException
    */

    @Override
    public JsonToken nextToken() throws JacksonException
    {
        _startNextToken();

        switch (_state) {
        case STATE_INITIAL:
            if (_schema == null) {
                _reportError("No Schema has been assigned: can not decode content");
                return null; // never gets here but needed for code analyzers benefit
            }
            _currentMessage = _schema.getRootType();
            _currentField = _currentMessage.firstField();
            _state = STATE_ROOT_KEY;
            _streamReadContext.setMessageType(_currentMessage);
            return _updateToken(JsonToken.START_OBJECT);

        case STATE_ROOT_KEY:
            // end-of-input?
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _state = STATE_ROOT_END;
                    _streamReadContext.setCurrentName(null);
                    return _updateToken(JsonToken.END_OBJECT);
                }
            }
            return _handleRootKey(_decodeVInt());
        case STATE_ROOT_VALUE:
            {
                return _updateToken(_readNextValue(_currentField.type, STATE_ROOT_KEY));
            }
        case STATE_NESTED_KEY:
            if (_checkEnd()) { // will update _streamReadContext
                return _updateToken(JsonToken.END_OBJECT);
            }
            return _handleNestedKey(_decodeVInt());

        case STATE_ARRAY_START:
            _streamReadContext = _streamReadContext.createChildArrayContext(_currentField);
            streamReadConstraints().validateNestingDepth(_streamReadContext.getNestingDepth());
            _state = STATE_ARRAY_VALUE_FIRST;
            return _updateToken(JsonToken.START_ARRAY);

        case STATE_ARRAY_START_PACKED:

            int len = _decodeLength();
            int newEnd = _inputPtr + len;
            // Guard against integer overflow: _inputPtr and len are both non-negative,
            // so a result smaller than _inputPtr means the sum wrapped.
            if (newEnd < _inputPtr) {
                _reportErrorF("Packed array length overflows for field '%s': ptr=%d, len=%d",
                        _currentField.name, _inputPtr, len);
            }

            // First: validate that we do not extend past end offset of enclosing message
            if (!_streamReadContext.inRoot()) {
                if (newEnd > _currentEndOffset) {
                    _reportErrorF("Packed array for field '%s' (of type %s) extends past end of enclosing message: %d > %d (length: %d)",
                            _currentField.name, _currentMessage.getName(), newEnd, _currentEndOffset, len);
                }
            }
            _currentEndOffset = newEnd;
            _streamReadContext = _streamReadContext.createChildArrayContext(_currentField, newEnd);
            streamReadConstraints().validateNestingDepth(_streamReadContext.getNestingDepth());
            _state = STATE_ARRAY_VALUE_PACKED;
            return _updateToken(JsonToken.START_ARRAY);

        case STATE_ARRAY_VALUE_FIRST: // unpacked
            // false -> not root... or should we check?
            return _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_OTHER));

        case STATE_ARRAY_VALUE_OTHER: // unpacked
            if (_checkEnd()) { // need to check constraints set by surrounding Message (object)
                return _updateToken(JsonToken.END_ARRAY);
            }
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    ProtobufReadContext parent = _streamReadContext.getParent();
                    // Ok to end if and only if root value
                    if (!parent.inRoot()) {
                        _reportInvalidEOF();
                    }
                    _streamReadContext = parent;
                    _currentField = parent.getField();
                    _state = STATE_MESSAGE_END;
                    return _updateToken(JsonToken.END_ARRAY);
                }
            }
            {
                int tag = _decodeVInt();
                // expected case: another value in same array
                if (_currentField.id == (tag >> 3)) {
                    return _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_OTHER));
                }
                // otherwise, different field, need to end this array
                _nextTag = tag;
                ProtobufReadContext parent = _streamReadContext.getParent();
                _streamReadContext = parent;
                _currentField = parent.getField();
                _state = STATE_ARRAY_END;
                return _updateToken(JsonToken.END_ARRAY);
            }

        case STATE_ARRAY_VALUE_PACKED:
            if (_checkEnd()) { // need to check constraints of this array itself
                return _updateToken(JsonToken.END_ARRAY);
            }
            return _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_PACKED));

        case STATE_ARRAY_END: // only used with unpacked and with "_nextTag"

            // We have returned END_ARRAY; now back to similar to STATE_ROOT_KEY / STATE_NESTED_KEY

            // First, similar to STATE_ROOT_KEY:
            if (_streamReadContext.inRoot()) {
                return _handleRootKey(_nextTag);
            }
            return _handleNestedKey(_nextTag);

        case STATE_NESTED_VALUE:
            return _updateToken(_readNextValue(_currentField.type, STATE_NESTED_KEY));

        case STATE_MAP_START:
            // [dataformats-binary#712] Map field tag already consumed; push map context
            // (inherits enclosing end offset like an unpacked array) and open as Object
            _streamReadContext = _streamReadContext.createChildMapContext(_currentField, _currentEndOffset);
            _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
            _state = STATE_MAP_ENTRY_FIRST;
            return _updateToken(JsonToken.START_OBJECT);

        case STATE_MAP_ENTRY_FIRST: // map field tag already consumed
            return _updateToken(_openMapEntry());

        case STATE_MAP_ENTRY_END:
            // Entry may still hold content the value read did not consume (unknown
            // fields, or a `key` that followed the value); resolve it, then pop.
            _finishMapEntry();
            // fall through to iterating the next entry

        case STATE_MAP_ENTRY_OTHER:
            if (_checkEnd()) { // reached end of enclosing message: map ends
                return _updateToken(JsonToken.END_OBJECT);
            }
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    ProtobufReadContext parent = _streamReadContext.getParent();
                    // Ok to end only if this map is a root-level value
                    if (!parent.inRoot()) {
                        _reportInvalidEOF();
                    }
                    _streamReadContext = parent;
                    _currentField = parent.getField();
                    _currentMessage = parent.getMessageType(); // as below: leave no entry type behind
                    _state = STATE_MESSAGE_END;
                    return _updateToken(JsonToken.END_OBJECT);
                }
            }
            {
                int tag = _decodeVInt();
                // expected case: another entry for the same map field
                if (_currentField.id == (tag >> 3)) {
                    return _updateToken(_openMapEntry());
                }
                // otherwise a different field: end this map, replay tag in parent
                _nextTag = tag;
                ProtobufReadContext parent = _streamReadContext.getParent();
                _streamReadContext = parent;
                _currentField = parent.getField();
                // ... and restore the enclosing message: while iterating entries
                // `_currentMessage` is the synthetic entry type, and the replayed tag is
                // looked up against it whenever the `next`-field chain misses (which it
                // does for any tag gap after the map)
                _currentMessage = parent.getMessageType();
                _state = STATE_ARRAY_END; // reused: replays _nextTag as a key
                return _updateToken(JsonToken.END_OBJECT);
            }

        case STATE_MAP_VALUE:
            return _updateToken(_readMapValue());

        case STATE_MESSAGE_END: // occurs if we end with array
            _state = STATE_ROOT_END;
            _streamReadContext.setCurrentName(null);
            return _updateToken(JsonToken.END_OBJECT);

        case STATE_ROOT_END: // returned END_OBJECT, now close on next call
            close(); // sets state to STATE_CLOSED
            return null;

        case STATE_CLOSED:
            return null;

        default:
        }
        VersionUtil.throwInternal();
        return null;
    }

    /**
     * Per-token state reset shared by {@link #nextToken()}, {@link #nextStringValue()}
     * and the optimized {@code nextName*()} methods [#879].
     */
    private void _startNextToken() throws JacksonException
    {
        _numTypesValid = NR_UNKNOWN;
        // For longer tokens (text, binary), we'll only read when requested
        if (_tokenIncomplete) {
            _tokenIncomplete = false;
            _skipBytes(_decodedLength);
        }
        _tokenInputTotal = _currInputProcessed + _inputPtr;
        // also: clear any data retained so far
        _binaryValue = null;
    }

    private boolean _checkEnd() throws JacksonException
    {
        if (_inputPtr < _currentEndOffset) {
            return false;
        }
        if (_inputPtr > _currentEndOffset) {
            _reportErrorF("Decoding: current inputPtr (%d) exceeds end offset (%d) (for message of type %s): corrupt content?",
                    _inputPtr, _currentEndOffset, _currentMessage.getName());
        }
        ProtobufReadContext parentCtxt = _streamReadContext.getParent();
        _streamReadContext = parentCtxt;
        _currentMessage = parentCtxt.getMessageType();
        _currentEndOffset = parentCtxt.getEndOffset();
        _currentField = parentCtxt.getField();
        // [dataformats-binary#712] If we popped back into a map whose entry is still open,
        // that entry's message-typed value has just ended: the entry is finished as far as
        // tokens go, so drain and close it (in STATE_MAP_ENTRY_END) rather than treating
        // leftover entry content as fields of a nested message -- doing the latter would
        // emit a second END_OBJECT.
        if (parentCtxt.isEntryOpen()) {
            _state = STATE_MAP_ENTRY_END;
            return true;
        }
        if (_streamReadContext.inRoot()) {
            _state =  STATE_ROOT_KEY;
        } else if (_streamReadContext.inArray()) {
            _state = _currentField.packed ? STATE_ARRAY_VALUE_PACKED : STATE_ARRAY_VALUE_OTHER;
        } else if (_streamReadContext.inMap()) {
            // popped back into a map (e.g. from a message-typed value): iterate entries
            _state = STATE_MAP_ENTRY_OTHER;
        } else {
            _state = STATE_NESTED_KEY;
        }
        return true;
    }

    private JsonToken _handleRootKey(int tag) throws JacksonException
    {
        int wireType = (tag & 0x7);
        final int id = (tag >> 3);

        ProtobufField f;
        if (_currentField != null) {
            if ((f = _currentField.nextOrThisIf(id)) == null) {
                if ((f = _currentMessage.field(id)) == null) {
                    return _skipUnknownField(id, wireType);
                }
            }
        } else {
            if ((f = _currentMessage.field(id)) == null) {
                return _skipUnknownField(id, wireType);
            }
        }
        _streamReadContext.setCurrentName(f.name);
        // otherwise quickly validate compatibility
        if (!f.isValidFor(wireType)) {
            _reportIncompatibleType(f, wireType);
        }
        // map / array / single value?
        _state = _stateAfterFieldName(f, wireType, STATE_ROOT_VALUE);
        _currentField = f;
        return _updateToken(JsonToken.PROPERTY_NAME);
    }

    private JsonToken _handleNestedKey(int tag) throws JacksonException
    {
        int wireType = (tag & 0x7);
        int id = (tag >> 3);

        ProtobufField f;
        if (_currentField != null) {
            if ((f = _currentField.nextOrThisIf(id)) == null) {
                if ((f = _currentMessage.field(id)) == null) {
                    return _skipUnknownField(id, wireType);
                }
            }
        } else {
            if ((f = _currentMessage.field(id)) == null) {
                return _skipUnknownField(id, wireType);
            }
        }
        _streamReadContext.setCurrentName(f.name);
        if (!f.isValidFor(wireType)) {
            _reportIncompatibleType(f, wireType);
        }

        // map / array / single value?
        _state = _stateAfterFieldName(f, wireType, STATE_NESTED_VALUE);
        _currentField = f;
        return _updateToken(JsonToken.PROPERTY_NAME);
    }

    private JsonToken _readNextValue(FieldType t, int nextState) throws JacksonException
    {
        JsonToken type;

        switch (_currentField.type) {
        case DOUBLE:
            _numberDouble = Double.longBitsToDouble(_decode64Bits());
            _numTypesValid = NR_DOUBLE;
            type = JsonToken.VALUE_NUMBER_FLOAT;
            break;
        case FLOAT:
            _numberFloat = Float.intBitsToFloat(_decode32Bits());
            _numTypesValid = NR_FLOAT;
            type =  JsonToken.VALUE_NUMBER_FLOAT;
            break;
        case VINT32_Z:
            _numberInt = ProtobufUtil.zigzagDecode(_decodeVInt());
            _numTypesValid = NR_INT;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case VINT64_Z:
            _numberLong = ProtobufUtil.zigzagDecode(_decodeVLong());
            _numTypesValid = NR_LONG;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case VINT32_STD:
            _numberInt = _decodeVInt();
            _numTypesValid = NR_INT;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case VINT64_STD:
            _numberLong = _decodeVLong();
            _numTypesValid = NR_LONG;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case FIXINT32:
            _numberInt = _decode32Bits();
            _numTypesValid = NR_INT;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case FIXINT64:
            _numberLong = _decode64Bits();
            _numTypesValid = NR_LONG;
            type =  JsonToken.VALUE_NUMBER_INT;
            break;
        case BOOLEAN:
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            {
                int i = _inputBuffer[_inputPtr++];
                // let's be strict here. But keep in mind that it's zigzag encoded so
                // we shall value values of '1' and '2'
                if (i == 1) {
                    type = JsonToken.VALUE_TRUE;
                } else if (i == 0) {
                    type = JsonToken.VALUE_FALSE;
                } else {
                    _reportError(String.format("Invalid byte value for bool field %s: 0x%2x; should be either 0x0 or 0x1",
                            _currentField.name, i));
                    type = null;
                }
            }
            break;

        case STRING:
            {
                int len = _decodeLength();
                _decodedLength = len;
                if (len == 0) {
                    _textBuffer.resetWithEmpty();
                } else {
                    _tokenIncomplete = true;
                }
            }
            type = JsonToken.VALUE_STRING;
            break;

        case BYTES:
            {
                int len = _decodeLength();
                _decodedLength = len;
                if (len == 0) {
                    _binaryValue = ByteArrayBuilder.NO_BYTES;
                } else {
                    _tokenIncomplete = true;
                }
            }
            type = JsonToken.VALUE_EMBEDDED_OBJECT;
            break;

        case ENUM:
            {
                int ix = _decodeLength();
                String enumStr = null;
                if (!_currentField.isStdEnum
                        || ProtobufReadFeature.READ_ENUMS_AS_STRINGS.enabledIn(_formatFeatures)) {
                    enumStr = _currentField.findEnumByIndex(ix);
                }
                if (_currentField.isStdEnum && (enumStr == null)) {
                    // Unknown ids passed as-is: databind handles them (see
                    // `ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE`)
                    _numberInt = ix;
                    _numTypesValid = NR_INT;
                    type =  JsonToken.VALUE_NUMBER_INT;
                } else {
                    if (enumStr == null) {
                        if (ProtobufReadFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE.enabledIn(_formatFeatures)) {
                            enumStr = _currentField.getDefaultEnumValueName();
                        } else {
                            _reportErrorF("Unknown id %d (for enum field %s)", ix, _currentField.name);
                        }
                    }
                    type = JsonToken.VALUE_STRING;
                    _textBuffer.resetWithString(enumStr);
                }
            }
            break;

        case MESSAGE:
            {
                ProtobufMessage msg = _currentField.getMessageType();
                _currentMessage = msg;
                int len = _decodeLength();
                int newEnd = _inputPtr + len;
                // Guard against integer overflow: _inputPtr and len are both non-negative,
                // so a result smaller than _inputPtr means the sum wrapped.
                if (newEnd < _inputPtr) {
                    _reportErrorF("Message length overflows for field '%s': ptr=%d, len=%d",
                            _currentField.name, _inputPtr, len);
                }

                // First: validate that we do not extend past end offset of enclosing message
                if (newEnd > _currentEndOffset) {
                    _reportErrorF("Message for field '%s' (of type %s) extends past end of enclosing message: %d > %d (length: %d)",
                            _currentField.name, msg.getName(), newEnd, _currentEndOffset, len);
                }
                _currentEndOffset = newEnd;
                _state = STATE_NESTED_KEY;
                _streamReadContext = _streamReadContext.createChildObjectContext(msg, _currentField, newEnd);
                streamReadConstraints().validateNestingDepth(_streamReadContext.getNestingDepth());
                _currentField = msg.firstField();
            }
            return JsonToken.START_OBJECT;

        default:
            throw new UnsupportedOperationException("Type "+_currentField.type+" not yet supported");
        }
        _state = nextState;
        return type;
    }

    private JsonToken _skipUnknownField(int tag, int wireType) throws JacksonException
    {
        // First: is this even allowed?
        if (!isEnabled(StreamReadFeature.IGNORE_UNDEFINED)) {
            _reportErrorF("Undefined property (id %d, wire type %d) for message type %s: not allowed to ignore, as `StreamReadFeature.IGNORE_UNDEFINED` disabled",
                    tag, wireType, _currentMessage.getName());
        }
        // [dataformats-binary#881]: root vs nested from context, not `_state`, which may
        // also be STATE_ARRAY_END (key replayed after an unpacked array or map)
        final boolean inRoot = _streamReadContext.inRoot();
        while (true) {
            _skipUnknownValue(wireType);
            // 05-Dec-2017, tatu: as per [#126] seems like we need to check this not just for
            //    STATE_NESTED_KEY but for arrays too at least?
            if (_checkEnd()) { // updates _streamReadContext
                return _updateToken(JsonToken.END_OBJECT);
            }
            if (!inRoot) {
                if (_inputPtr >= _inputEnd) {
                    loadMoreGuaranteed();
                }
            } else if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _state = STATE_ROOT_END;
                    _streamReadContext.setCurrentName(null);
                    return _updateToken(JsonToken.END_OBJECT);
                }
            }
            // Token location is that of the next field's tag, not the skipped one's
            _tokenInputTotal = _currInputProcessed + _inputPtr;
            tag = _decodeVInt();

            wireType = (tag & 0x7);
            // Note: may be null; if so, value needs to be skipped
            if (_findField(tag >> 3) == null) {
                continue;
            }
            _streamReadContext.setCurrentName(_currentField.name);
            // otherwise quickly validate compatibility
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }
            // 30-Apr-2025, tatu: [dataformats-binary#584] may be called for root and nested
            // [dataformats-binary#881]: map / array / single value, from actual wire type
            _state = _stateAfterFieldName(_currentField, wireType,
                    inRoot ? STATE_ROOT_VALUE : STATE_NESTED_VALUE);
            return _updateToken(JsonToken.PROPERTY_NAME);
        }
    }

    private void _skipUnknownValue(int wireType) throws JacksonException
    {
        switch (wireType) {
        case WireType.VINT:
            _skipVInt();
            break;
        case WireType.FIXED_32BIT:
            _skipBytes(4);
            break;
        case WireType.FIXED_64BIT:
            _skipBytes(8);
            break;
        case WireType.LENGTH_PREFIXED:
            int len = _decodeLength();
            _skipBytes(len);
            break;
        default:
            _reportError(String.format("Unrecognized wire type 0x%x for unknown field within message of type %s)",
                    wireType, _currentMessage.getName()));
        }
    }

    /*
    /**********************************************************************
    /* Internal methods, `map<K,V>` decoding [dataformats-binary#712]
    /**********************************************************************
     */

    /**
     * Opens the next {@code map} entry sub-message (whose length prefix is at the current
     * position), reads its key (tag 1, possibly absent), and surfaces the key as the
     * current field name. Leaves {@link #_currentField} pointing at the value field and
     * transitions to {@link #STATE_MAP_VALUE}.
     *<p>
     * No context is pushed for the entry: its key/value pair is a single member of the
     * map Object, so making it a context would report -- and charge against
     * {@code maxNestingDepth} -- a nesting level that the equivalent JSON does not have.
     * The entry's bound lives on the map context instead.
     */
    private JsonToken _openMapEntry() throws JacksonException
    {
        final ProtobufField mapField = _currentField;
        final int len = _decodeLength();
        final int newEnd = _inputPtr + len;
        // Guard against integer overflow (see MESSAGE handling in _readNextValue)
        if (newEnd < _inputPtr) {
            _reportErrorF("Map entry length overflows for field '%s': ptr=%d, len=%d",
                    mapField.name, _inputPtr, len);
        }
        if (newEnd > _currentEndOffset) {
            _reportErrorF("Map entry for field '%s' extends past end of enclosing message: %d > %d (length: %d)",
                    mapField.name, newEnd, _currentEndOffset, len);
        }
        _streamReadContext.startMapEntry(newEnd);
        _currentEndOffset = newEnd;
        _currentMessage = mapField.getMessageType();

        final ProtobufField keyField = mapField.getKeyField();
        // Read the key (tag 1). It may be absent (proto3 default), and unknown fields may
        // (rarely) precede it; if the value (tag 2) is seen first, stash it.
        _mapValueTag = 0;
        String keyName = null;
        while (keyName == null) {
            // NOTE: must test against `_currentEndOffset`, not the local `newEnd`: reads
            // below may trigger a buffer reload, which rebases all end offsets (see
            // `ProtobufReadContext.adjustEnd()`) and so leaves the local stale.
            if (_inputPtr >= _currentEndOffset) { // empty (or key-less) entry
                keyName = _defaultMapKeyName(keyField);
                break;
            }
            final int tag = _decodeVInt();
            final int id = (tag >> 3);
            final int wireType = (tag & 0x7);
            if (id == 1) {
                keyName = _readMapKeyValue(keyField, wireType);
            } else if (id == 2) {
                keyName = _defaultMapKeyName(keyField); // key omitted; this is the value
                _mapValueTag = tag;
            } else {
                _skipUnknownValue(wireType); // unknown field inside entry: keep scanning
            }
        }
        _streamReadContext.setCurrentName(keyName);
        _currentField = mapField.getValueField();
        _state = STATE_MAP_VALUE;
        return JsonToken.PROPERTY_NAME;
    }

    /**
     * Reads the value of the current {@code map} entry (tag 2), synthesizing a proto3
     * default when the value is absent. In every case the entry context is left in place
     * and torn down later, from {@link #STATE_MAP_ENTRY_END}: for message values the
     * nested Object is streamed first, and even for scalars the value's bytes may not
     * have been consumed yet (length-prefixed values are skipped lazily).
     */
    private JsonToken _readMapValue() throws JacksonException
    {
        final ProtobufField valueField = _currentField;
        int tag;
        if (_mapValueTag != 0) {
            tag = _mapValueTag;
            _mapValueTag = 0;
        } else {
            while (true) {
                if (_inputPtr >= _currentEndOffset) { // value absent -> proto3 default
                    _state = STATE_MAP_ENTRY_END;
                    return _mapDefaultValueToken(valueField);
                }
                tag = _decodeVInt();
                final int id = (tag >> 3);
                if (id == 2) {
                    break;
                }
                if (id == 1) {
                    // 'key' was already read (or defaulted) before we got here, so this
                    // is a second one; a forward-only parser can not surface both.
                    _reportErrorF("Unsupported `map` entry encoding for field '%s': duplicate 'key' (id 1) before 'value' (id 2)",
                            _mapFieldName());
                }
                _skipUnknownValue(tag & 0x7); // unknown field inside entry
            }
        }
        final int wireType = (tag & 0x7);
        if (!valueField.isValidFor(wireType)) {
            _reportIncompatibleType(valueField, wireType);
        }
        if (valueField.type == FieldType.MESSAGE) {
            // pushes value context (under the entry); entry torn down once that ends
            return _readNextValue(valueField.type, STATE_NESTED_KEY);
        }
        return _readNextValue(valueField.type, STATE_MAP_ENTRY_END);
    }

    /**
     * Consumes whatever remains of the current {@code map} entry once its value has been
     * surfaced, then pops the entry. Trailing unknown fields are skipped; a {@code key}
     * (tag 1) arriving after the value can not be surfaced (the field name was already
     * emitted, and the input is forward-only), so it is reported rather than dropped --
     * silently substituting the proto3 default key would yield wrong data.
     */
    private void _finishMapEntry() throws JacksonException
    {
        // NOTE: `_currentEndOffset` is the entry's end, and stays correct across buffer
        // reloads (which rebase it); the entry is still open at this point.
        while (_inputPtr < _currentEndOffset) {
            final int tag = _decodeVInt();
            if ((tag >> 3) == 1) {
                _reportErrorF("Unsupported `map` entry encoding for field '%s': 'key' (id 1) follows 'value' (id 2) within the entry",
                        _mapFieldName());
            }
            _skipUnknownValue(tag & 0x7);
        }
        _closeMapEntry();
    }

    /**
     * @return Name of the {@code map} field whose entry is currently being decoded.
     */
    private String _mapFieldName() {
        final ProtobufField f = _streamReadContext.getMapField();
        return (f == null) ? "UNKNOWN" : f.name;
    }

    /**
     * Ends the current {@code map} entry, restoring the map context's own bounds so the
     * next entry (or the end of the map) can be read.
     */
    private void _closeMapEntry()
    {
        _streamReadContext.closeMapEntry();
        _currentMessage = _streamReadContext.getMessageType();
        _currentEndOffset = _streamReadContext.getEndOffset();
        // `_field` may have been overwritten while a message-valued entry was streamed
        _currentField = _streamReadContext.getMapField();
        _state = STATE_MAP_ENTRY_OTHER;
    }

    /**
     * Reads a {@code map} key value (tag 1 already consumed) and renders it as the String
     * used for the JSON field name. Key types are restricted to integral / {@code bool} /
     * {@code string} (validated during schema resolution).
     */
    private String _readMapKeyValue(ProtobufField keyField, int wireType) throws JacksonException
    {
        switch (keyField.type) {
        case STRING:
            return _readStringKey();
        case BOOLEAN:
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            {
                // Same strictness as for `bool` values (see `_readNextValue()`): anything
                // other than 0x0/0x1 is corrupt content, not a truthy byte
                final int i = _inputBuffer[_inputPtr++];
                if (i == 1) {
                    return "true";
                }
                if (i == 0) {
                    return "false";
                }
                _reportError(String.format("Invalid byte value for bool `map` key field %s: 0x%2x; should be either 0x0 or 0x1",
                        keyField.name, i));
            }
            return null; // never reached
        case VINT32_Z:
            return Integer.toString(ProtobufUtil.zigzagDecode(_decodeVInt()));
        case VINT32_STD:
            return Integer.toString(_decodeVInt());
        case FIXINT32:
            return Integer.toString(_decode32Bits());
        case VINT64_Z:
            return Long.toString(ProtobufUtil.zigzagDecode(_decodeVLong()));
        case VINT64_STD:
            return Long.toString(_decodeVLong());
        case FIXINT64:
            return Long.toString(_decode64Bits());
        default:
            _reportError("Unsupported `map` key type "+keyField.type+" for field '"+keyField.name+"'");
            return null; // never reached
        }
    }

    /**
     * Proto3 default key name for an entry whose {@code key} is absent on the wire.
     */
    private String _defaultMapKeyName(ProtobufField keyField)
    {
        switch (keyField.type) {
        case STRING:
            return "";
        case BOOLEAN:
            return "false";
        default: // all integral key types
            return "0";
        }
    }

    /**
     * Reads a length-prefixed UTF-8 string (used for {@code string} map keys) into a Java
     * String, handling values that span input-buffer boundaries.
     */
    private String _readStringKey() throws JacksonException
    {
        final int len = _decodeLength();
        if (len == 0) {
            return "";
        }
        // [dataformats-binary#824]: map keys are exposed as property names, so
        //   need to enforce `maxNameLength` (on encoded length, as with CBOR).
        //   NOTE: `maxStringLength` is also enforced, by `TextBuffer`, when
        //   constructing the key String
        _streamReadConstraints.validateNameLength(len);
        // Compare against remaining input: `_inputPtr + len` may overflow
        if (len <= (_inputEnd - _inputPtr)) {
            return _finishShortText(len, true);
        }
        if (len >= _inputBuffer.length) {
            _finishLongText(len, true);
            return _textBuffer.contentsAsString();
        }
        _loadToHaveAtLeast(len);
        return _finishShortText(len, true);
    }

    /**
     * Produces the proto3 default value token for a {@code map} entry whose {@code value}
     * is absent on the wire, setting up numeric/text/binary state as needed.
     */
    private JsonToken _mapDefaultValueToken(ProtobufField valueField) throws JacksonException
    {
        switch (valueField.type) {
        case DOUBLE:
            _numberDouble = 0.0d;
            _numTypesValid = NR_DOUBLE;
            return JsonToken.VALUE_NUMBER_FLOAT;
        case FLOAT:
            _numberFloat = 0.0f;
            _numTypesValid = NR_FLOAT;
            return JsonToken.VALUE_NUMBER_FLOAT;
        case VINT32_Z:
        case VINT32_STD:
        case FIXINT32:
            _numberInt = 0;
            _numTypesValid = NR_INT;
            return JsonToken.VALUE_NUMBER_INT;
        case VINT64_Z:
        case VINT64_STD:
        case FIXINT64:
            _numberLong = 0L;
            _numTypesValid = NR_LONG;
            return JsonToken.VALUE_NUMBER_INT;
        case BOOLEAN:
            return JsonToken.VALUE_FALSE;
        case STRING:
            _textBuffer.resetWithEmpty();
            return JsonToken.VALUE_STRING;
        case BYTES:
            _binaryValue = ByteArrayBuilder.NO_BYTES;
            return JsonToken.VALUE_EMBEDDED_OBJECT;
        case ENUM:
            if (valueField.isStdEnum
                    && !ProtobufReadFeature.READ_ENUMS_AS_STRINGS.enabledIn(_formatFeatures)) {
                _numberInt = 0;
                _numTypesValid = NR_INT;
                return JsonToken.VALUE_NUMBER_INT;
            }
            {
                // Default is the first declared value, which need not have id 0
                // for non-standard enums (proto2)
                String enumStr = valueField.getDefaultEnumValueName();
                if (enumStr == null) {
                    _numberInt = 0;
                    _numTypesValid = NR_INT;
                    return JsonToken.VALUE_NUMBER_INT;
                }
                _textBuffer.resetWithString(enumStr);
                return JsonToken.VALUE_STRING;
            }
        case MESSAGE:
        default:
            return JsonToken.VALUE_NULL;
        }
    }

    /*
    /**********************************************************************
    /* Public API, traversal, optimized: nextName()
    /**********************************************************************
     */

    @Override
    public String nextName() throws JacksonException
    {
        // As in nextToken(): skip the rest of a value that was not read [#874],
        // reset per-token state [#879]
        _startNextToken();
        if (_state == STATE_ROOT_KEY) {
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _state = STATE_ROOT_END;
                    _streamReadContext.setCurrentName(null);
                    _updateToken(JsonToken.END_OBJECT);
                    return null;
                }
            }
            int tag = _decodeVInt();
            // inlined _handleRootKey()

            int wireType = (tag & 0x7);
            int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                // [dataformats-binary#881]: skip method fully handles following field, if any
                return (_skipUnknownField(id, wireType) == JsonToken.PROPERTY_NAME)
                        ? _currentField.name : null;
            }
            String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_ROOT_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return name;
        }
        if (_state == STATE_NESTED_KEY) {
            if (_checkEnd()) {
                _updateToken(JsonToken.END_OBJECT);
                return null;
            }
            int tag = _decodeVInt();
            // inlined '_handleNestedKey()'

            int wireType = (tag & 0x7);
            int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                // [dataformats-binary#881]: skip method fully handles following field, if any
                return (_skipUnknownField(id, wireType) == JsonToken.PROPERTY_NAME)
                        ? _currentField.name : null;
            }
            final String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_NESTED_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return name;
        }
        if (_state == STATE_MESSAGE_END) {
            _state = STATE_ROOT_END;
            _streamReadContext.setCurrentName(null);
            _updateToken(JsonToken.END_OBJECT);
            return null;
        }
        return (nextToken() == JsonToken.PROPERTY_NAME) ? currentName() : null;
    }

    @Override
    public boolean nextName(SerializableString sstr) throws JacksonException
    {
        // As in nextToken(): skip the rest of a value that was not read [#874],
        // reset per-token state [#879]
        _startNextToken();
        if (_state == STATE_ROOT_KEY) {
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _state = STATE_ROOT_END;
                    _streamReadContext.setCurrentName(null);
                    _updateToken(JsonToken.END_OBJECT);
                    return false;
                }
            }
            final int tag = _decodeVInt();
            // inlined _handleRootKey()

            final int wireType = (tag & 0x7);
            final int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                // [dataformats-binary#881]: skip method fully handles following field, if any
                return (_skipUnknownField(id, wireType) == JsonToken.PROPERTY_NAME)
                        && _currentField.name.equals(sstr.getValue());
            }
            String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_ROOT_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return name.equals(sstr.getValue());
        }
        if (_state == STATE_NESTED_KEY) {
            if (_checkEnd()) { // updates _streamReadContext
                _updateToken(JsonToken.END_OBJECT);
                return false;
            }
            final int tag = _decodeVInt();
            // inlined '_handleNestedKey()'

            final int wireType = (tag & 0x7);
            final int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                // [dataformats-binary#881]: skip method fully handles following field, if any
                return (_skipUnknownField(id, wireType) == JsonToken.PROPERTY_NAME)
                        && _currentField.name.equals(sstr.getValue());
            }
            final String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_NESTED_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return name.equals(sstr.getValue());
        }
        if (_state == STATE_MESSAGE_END) {
            _state = STATE_ROOT_END;
            _streamReadContext.setCurrentName(null);
            _updateToken(JsonToken.END_OBJECT);
            return false;
        }
        return (nextToken() == JsonToken.PROPERTY_NAME) && sstr.getValue().equals(currentName());
    }

    @Override
    public int nextNameMatch(PropertyNameMatcher matcher) throws JacksonException
    {
        // As in nextToken(): skip the rest of a value that was not read [#874],
        // reset per-token state [#879]
        _startNextToken();
        if (_state == STATE_ROOT_KEY) {
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    _state = STATE_ROOT_END;
                    _streamReadContext.setCurrentName(null);
                    _updateToken(JsonToken.END_OBJECT);
                    return PropertyNameMatcher.MATCH_END_OBJECT;
                }
            }
            final int tag = _decodeVInt();
            // inlined _handleRootKey()

            int wireType = (tag & 0x7);
            final int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                JsonToken t = _skipUnknownField(id, wireType);
                // [dataformats-binary#881]: skip method fully handles following field, if any
                // (replaces [dataformats-binary#202] wire type reset)
                if (t != JsonToken.PROPERTY_NAME) {
                    return (t == JsonToken.END_OBJECT)
                            ? PropertyNameMatcher.MATCH_END_OBJECT : PropertyNameMatcher.MATCH_ODD_TOKEN;
                }
                return matcher.matchName(_currentField.name);
            }
            String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_ROOT_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return matcher.matchName(name);
        }
        if (_state == STATE_NESTED_KEY) {
            if (_checkEnd()) { // updates _streamReadContext
                _updateToken(JsonToken.END_OBJECT);
                return PropertyNameMatcher.MATCH_END_OBJECT;
            }
            final int tag = _decodeVInt();
            // inlined '_handleNestedKey()'

            int wireType = (tag & 0x7);
            final int id = (tag >> 3);

            ProtobufField f = _findField(id);
            if (f == null) {
                JsonToken t = _skipUnknownField(id, wireType);
                // [dataformats-binary#881]: skip method fully handles following field, if any
                // (replaces [dataformats-binary#202] wire type reset)
                if (t != JsonToken.PROPERTY_NAME) {
                    return (t == JsonToken.END_OBJECT)
                            ? PropertyNameMatcher.MATCH_END_OBJECT : PropertyNameMatcher.MATCH_ODD_TOKEN;
                }
                return matcher.matchName(_currentField.name);
            }
            final String name = _currentField.name;
            _streamReadContext.setCurrentName(name);
            if (!_currentField.isValidFor(wireType)) {
                _reportIncompatibleType(_currentField, wireType);
            }

            // map / array / single value?
            _state = _stateAfterFieldName(_currentField, wireType, STATE_NESTED_VALUE);
            _updateToken(JsonToken.PROPERTY_NAME);
            return matcher.matchName(name);
        }
        if (_state == STATE_MESSAGE_END) {
            _state = STATE_ROOT_END;
            _streamReadContext.setCurrentName(null);
            _updateToken(JsonToken.END_OBJECT);
            return PropertyNameMatcher.MATCH_END_OBJECT;
        }
        // 13-Nov-2017, tatu: Can this ever return a field name?
        return _nextNameMatch2(matcher);
    }

    private int _nextNameMatch2(PropertyNameMatcher matcher) throws JacksonException
    {
        JsonToken t = nextToken();
        if (t == JsonToken.PROPERTY_NAME) {
            return matcher.matchName(currentName());
        }
        if (t == JsonToken.END_OBJECT) {
            return PropertyNameMatcher.MATCH_END_OBJECT;
        }
        return PropertyNameMatcher.MATCH_ODD_TOKEN;
    }

    /*
    /**********************************************************************
    /* Public API, traversal, optimized: nextName()
    /**********************************************************************
     */

    @Override
    public String nextStringValue() throws JacksonException
    {
        // As in nextToken()
        _startNextToken();

        switch (_state) {
        case STATE_ROOT_VALUE:
            {
                final JsonToken t = _updateToken(_readNextValue(_currentField.type, STATE_ROOT_KEY));
                return (t == JsonToken.VALUE_STRING) ? getString() : null;
            }
        case STATE_NESTED_VALUE:
            {
                final JsonToken t = _updateToken(_readNextValue(_currentField.type, STATE_NESTED_KEY));
                return (t == JsonToken.VALUE_STRING) ? getString() : null;
            }
        case STATE_ARRAY_VALUE_FIRST: // unpacked
            if (_currentField.type == FieldType.STRING) {
                _state = STATE_ARRAY_VALUE_OTHER;
                break;
            }
            {
                final JsonToken t = _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_OTHER));
                return (t == JsonToken.VALUE_STRING) ? getString() : null;
            }
        case STATE_ARRAY_VALUE_OTHER: // unpacked
            if (_checkEnd()) { // need to check constraints set by surrounding Message (object)
                _updateToken(JsonToken.END_ARRAY);
                return null;
            }
            if (_inputPtr >= _inputEnd) {
                if (!loadMore()) {
                    ProtobufReadContext parent = _streamReadContext.getParent();
                    // Ok to end if and only if root value
                    if (!parent.inRoot()) {
                        _reportInvalidEOF();
                    }
                    _streamReadContext = parent;
                    _currentField = parent.getField();
                    _state = STATE_MESSAGE_END;
                    _updateToken(JsonToken.END_ARRAY);
                    return null;
                }
            }
            {
                int tag = _decodeVInt();
                // expected case: another value in same array
                if (_currentField.id == (tag >> 3)) {
                    if (_currentField.type == FieldType.STRING) {
                        break;
                    }
                    final JsonToken t = _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_OTHER));
                    return (t == JsonToken.VALUE_STRING) ? getString() : null;
                }
                // otherwise, different field, need to end this array
                _nextTag = tag;
                ProtobufReadContext parent = _streamReadContext.getParent();
                _streamReadContext = parent;
                _currentField = parent.getField();
            }
            _state = STATE_ARRAY_END;
            _updateToken(JsonToken.END_ARRAY);
            return null;

        case STATE_ARRAY_VALUE_PACKED:
            if (_checkEnd()) { // need to check constraints of this array itself
                _updateToken(JsonToken.END_ARRAY);
                return null;
            }
            if (_currentField.type != FieldType.STRING) {
                final JsonToken t = _updateToken(_readNextValue(_currentField.type, STATE_ARRAY_VALUE_PACKED));
                return (t == JsonToken.VALUE_STRING) ? getString() : null;
            }
            break;
        default:
            return (nextToken() == JsonToken.VALUE_STRING) ? getString() : null;
        }

        // At this point we know we have text token so:
        final int len = _decodeLength();
        _decodedLength = len;
        _updateToken(JsonToken.VALUE_STRING);
        if (len == 0) {
            _textBuffer.resetWithEmpty();
            return "";
        }
        // Compare against remaining input: `_inputPtr + len` may overflow
        if (len <= (_inputEnd - _inputPtr)) {
            return _finishShortText(len, false);
        }
        _finishToken();
        return _textBuffer.contentsAsString();
    }

    /**
     * Determines the parser state to enter right after surfacing a {@code FIELD_NAME}
     * for the given field: a {@code map} opens as an Object, a {@code repeated} field as
     * an Array (packed or unpacked per wire type), everything else reads a single value.
     *
     * @since 2.21.6 [dataformats-binary#712]
     */
    private int _stateAfterFieldName(ProtobufField f, int wireType, int scalarValueState)
    {
        if (f.isMap) {
            return STATE_MAP_START;
        }
        if (f.repeated) {
            // [dataformats-binary#134] packed-vs-unpacked from the actual wire type
            return f.isPackedInWire(wireType) ? STATE_ARRAY_START_PACKED : STATE_ARRAY_START;
        }
        return scalarValueState;
    }

    private final ProtobufField _findField(int id)
    {
        ProtobufField f;
        if ((_currentField == null) || (f = _currentField.nextOrThisIf(id)) == null) {
            f = _currentMessage.field(id);
        }
        _currentField = f;
        return f;
    }

    /*
    /**********************************************************************
    /* Public API, access to token information, text
    /**********************************************************************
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
        if (_currToken == JsonToken.VALUE_STRING) {
            if (_tokenIncomplete) {
                // inlined '_finishToken()`
                final int len = _decodedLength;
                // Compare against remaining input: `_inputPtr + len` may overflow
                if (len <= (_inputEnd - _inputPtr)) {
                    _tokenIncomplete = false;
                    return _finishShortText(len, false);
                }
                _finishToken();
            }
            return _textBuffer.contentsAsString();
        }
        // incompleteness ok for binary; won't result in usable text anyway
        JsonToken t = _currToken;
        if (t == null) { // null only before/after document
            return null;
        }
        if (t == JsonToken.PROPERTY_NAME) {
            return _streamReadContext.currentName();
        }
        if (t.isNumeric()) {
            return getNumberValue().toString();
        }
        return _currToken.asString();
    }

    @Override
    public char[] getStringCharacters() throws JacksonException
    {
        if (_currToken != null) { // null only before/after document
            if (_tokenIncomplete) {
                _finishToken();
            }
            switch (_currToken) {
            case VALUE_STRING:
                return _textBuffer.getTextBuffer();
            case PROPERTY_NAME:
                return _streamReadContext.currentName().toCharArray();
                // fall through
            case VALUE_NUMBER_INT:
            case VALUE_NUMBER_FLOAT:
                return getNumberValue().toString().toCharArray();

            default:
                return _currToken.asCharArray();
            }
        }
        return null;
    }

    @Override
    public int getStringLength() throws JacksonException
    {
        if (_currToken != null) { // null only before/after document
            if (_tokenIncomplete) {
                _finishToken();
            }
            switch (_currToken) {
            case VALUE_STRING:
                return _textBuffer.size();
            case PROPERTY_NAME:
                return _streamReadContext.currentName().length();
            case VALUE_NUMBER_INT:
            case VALUE_NUMBER_FLOAT:
                return getNumberValue().toString().length();
            default:
                // fall through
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
        if (_currToken == JsonToken.VALUE_STRING) {
            if (_tokenIncomplete) {
                // inlined '_finishToken()`
                final int len = _decodedLength;
                // Compare against remaining input: `_inputPtr + len` may overflow
                if (len <= (_inputEnd - _inputPtr)) {
                    _tokenIncomplete = false;
                    return _finishShortText(len, false);
                }
                _finishToken();
            }
            return _textBuffer.contentsAsString();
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

    @Override // since 2.8
    public int getString(Writer writer) throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            try {
                if (_tokenIncomplete) {
                    // inlined '_finishToken()`
                    final int len = _decodedLength;
                    // Compare against remaining input: `_inputPtr + len` may overflow
                    if (len <= (_inputEnd - _inputPtr)) {
                        _tokenIncomplete = false;
                        _finishShortText(len, false);
                    } else {
                        _finishToken();
                    }
                }
                return _textBuffer.contentsToWriter(writer);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
        }
        // [dataformats-binary#846]: numbers are not decoded into `_textBuffer`,
        // and binary values have no textual representation: so defer to
        // default implementation that goes through `getString()`
        return super.getString(writer);
    }

    /*
    /**********************************************************************
    /* Public API, access to token information, binary
    /**********************************************************************
     */

    @Override
    public byte[] getBinaryValue(Base64Variant b64variant) throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
        if (_currToken != JsonToken.VALUE_EMBEDDED_OBJECT ) {
            // TODO, maybe: support base64 for text?
            _reportError("Current token ("+_currToken+") not VALUE_EMBEDDED_OBJECT, can not access as binary");
        }
        return _binaryValue;
    }

    @Override
    public Object getEmbeddedObject() throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT ) {
            return _binaryValue;
        }
        return null;
    }

    @Override
    public int readBinaryValue(Base64Variant b64variant, OutputStream out) throws JacksonException
    {
        if (_currToken != JsonToken.VALUE_EMBEDDED_OBJECT ) {
            _reportError("Current token ("+_currToken+") not VALUE_EMBEDDED_OBJECT, can not access as binary");
        }

        // !!! TBI
        return -1;
    }

    /*
    /**********************************************************************
    /* Numeric accessors of public API
    /**********************************************************************
     */

    @Override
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
            if ((_numTypesValid & NR_LONG) != 0) {
                return NumberType.LONG;
            }
            if ((_numTypesValid & NR_INT) != 0) {
                return NumberType.INT;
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

    @Override // since 2.17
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

    @Override
    public int getIntValue() throws JacksonException
    {
        if ((_numTypesValid & NR_INT) == 0) {
            if (_numTypesValid == NR_UNKNOWN) { // not parsed at all
                _checkNumericValue(); // will also check event type
            }
            convertNumberToInt(); // let's make it so, if possible
        }
        return _numberInt;
    }

    @Override
    public long getLongValue() throws JacksonException
    {
        if ((_numTypesValid & NR_LONG) == 0) {
            if (_numTypesValid == NR_UNKNOWN) {
                _checkNumericValue();
            }
            convertNumberToLong();
        }
        return _numberLong;
    }

    @Override
    public BigInteger getBigIntegerValue() throws JacksonException
    {
        if ((_numTypesValid & NR_BIGINT) == 0) {
            if (_numTypesValid == NR_UNKNOWN) {
                _checkNumericValue();
            }
            convertNumberToBigInteger();
        }
        return _numberBigInt;
    }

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

    @Override
    public double getDoubleValue() throws JacksonException
    {
        if ((_numTypesValid & NR_DOUBLE) == 0) {
            if (_numTypesValid == NR_UNKNOWN) {
                _checkNumericValue();
            }
            convertNumberToDouble();
        }
        return _numberDouble;
    }

    @Override
    public BigDecimal getDecimalValue() throws JacksonException
    {
        if ((_numTypesValid & NR_BIGDECIMAL) == 0) {
            if (_numTypesValid == NR_UNKNOWN) {
                _checkNumericValue();
            }
            convertNumberToBigDecimal();
        }
        return _numberBigDecimal;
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
            throw _constructReadException("Current token (%s) not numeric, cannot use numeric value accessors", _currToken);
        }
    }

    protected void convertNumberToInt() throws JacksonException
    {
        // First, converting from long ought to be easy
        if ((_numTypesValid & NR_LONG) != 0) {
            // Let's verify it's lossless conversion by simple roundtrip
            int result = (int) _numberLong;
            if (((long) result) != _numberLong) {
                _reportError("Numeric value ("+getString()+") out of range of int");
            }
            _numberInt = result;
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            if (BI_MIN_INT.compareTo(_numberBigInt) > 0
                    || BI_MAX_INT.compareTo(_numberBigInt) < 0) {
                _reportOverflowInt();
            }
            _numberInt = _numberBigInt.intValue();
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            // Need to check boundaries
            if (_numberDouble < MIN_INT_D || _numberDouble > MAX_INT_D) {
                _reportOverflowInt();
            }
            _numberInt = (int) _numberDouble;
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            if (_numberFloat < MIN_INT_D || _numberFloat > MAX_INT_D) {
                _reportOverflowInt();
            }
            _numberInt = (int) _numberFloat;
        } else if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            if (BD_MIN_INT.compareTo(_numberBigDecimal) > 0
                || BD_MAX_INT.compareTo(_numberBigDecimal) < 0) {
                _reportOverflowInt();
            }
            _numberInt = _numberBigDecimal.intValue();
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_INT;
    }

    protected void convertNumberToLong() throws JacksonException
    {
        if ((_numTypesValid & NR_INT) != 0) {
            _numberLong = (long) _numberInt;
        } else if ((_numTypesValid & NR_BIGINT) != 0) {
            if (BI_MIN_LONG.compareTo(_numberBigInt) > 0
                    || BI_MAX_LONG.compareTo(_numberBigInt) < 0) {
                _reportOverflowLong();
            }
            _numberLong = _numberBigInt.longValue();
        } else if ((_numTypesValid & NR_DOUBLE) != 0) {
            if (_numberDouble < MIN_LONG_D || _numberDouble > MAX_LONG_D) {
                _reportOverflowLong();
            }
            _numberLong = (long) _numberDouble;
        } else if ((_numTypesValid & NR_FLOAT) != 0) {
            if (_numberFloat < MIN_LONG_D || _numberFloat > MAX_LONG_D) {
                _reportOverflowInt();
            }
            _numberLong = (long) _numberFloat;
        } else if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            if (BD_MIN_LONG.compareTo(_numberBigDecimal) > 0
                || BD_MAX_LONG.compareTo(_numberBigDecimal) < 0) {
                _reportOverflowLong();
            }
            _numberLong = _numberBigDecimal.longValue();
        } else {
            _throwInternal();
        }
        _numTypesValid |= NR_LONG;
    }

    protected void convertNumberToBigInteger() throws JacksonException
    {
        if ((_numTypesValid & NR_BIGDECIMAL) != 0) {
            // here it'll just get truncated, no exceptions thrown
            streamReadConstraints().validateBigIntegerScale(_numberBigDecimal.scale());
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

    protected void convertNumberToBigDecimal() throws JacksonException
    {
        // Note: this MUST start with more accurate representations, since we don't know which
        //  value is the original one (others get generated when requested)
        if ((_numTypesValid & (NR_DOUBLE | NR_FLOAT)) != 0) {
            // Let's parse from String representation, to avoid rounding errors that
            //non-decimal floating operations would incur
            final String text = getString();
            streamReadConstraints().validateFPLength(text.length());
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

        if (_currToken == JsonToken.VALUE_STRING) {
            final int len = _decodedLength;
            if (len > (_inputEnd - _inputPtr)) {
                // or if not, could we read?
                if (len >= _inputBuffer.length) {
                    // If not enough space, need different handling
                    _finishLongText(len, false);
                    return;
                }
                _loadToHaveAtLeast(len);
            }
            // offline for better optimization
            _finishShortText(len, false);
            return;
        }
        if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT) {
            _binaryValue = _finishBytes(_decodedLength);
            return;
        }
        // should never happen but:
        _throwInternal();
    }

    protected byte[] _finishBytes(int len) throws JacksonException
    {
        // If declared length exceeds buffered content, do not trust it for
        // up-front allocation: accumulate incrementally instead
        if (len > (_inputEnd - _inputPtr)) {
            return _finishLongBytes(len);
        }
        // Otherwise all content is buffered, can copy in one go
        byte[] b = new byte[len];
        System.arraycopy(_inputBuffer, _inputPtr, b, 0, len);
        _inputPtr += len;
        return b;
    }

    // Used when declared length exceeds buffered input: grows the result
    // as content is actually read, so a bogus length only fails at end-of-input
    private final byte[] _finishLongBytes(final int expLen) throws JacksonException
    {
        int len = expLen;
        final ByteArrayBuilder bb = _getByteArrayBuilder();
        while (len > 0) {
            if (_inputPtr >= _inputEnd) {
                _loadMoreForLongValue(JsonToken.VALUE_EMBEDDED_OBJECT, expLen, expLen - len);
            }
            int toAdd = Math.min(len, _inputEnd - _inputPtr);
            bb.write(_inputBuffer, _inputPtr, toAdd);
            _inputPtr += toAdd;
            len -= toAdd;
        }
        return bb.toByteArray();
    }

    // Loads more content for long String/Binary value; if none available,
    // reports EOF with expected/actual length
    private final void _loadMoreForLongValue(JsonToken type, int expLen, int found)
        throws JacksonException
    {
        if (!loadMore()) {
            final String desc = (type == JsonToken.VALUE_STRING) ? "String" : "Binary";
            _reportInvalidEOF(String.format(" for %s value: expected %d bytes, only found %d",
                    desc, expLen, found), type);
        }
    }

    private final String _finishShortText(int len, boolean isName) throws JacksonException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        if (outBuf.length < len) { // one minor complication
            outBuf = _textBuffer.expandCurrentSegment(len);
        }
        int outPtr = 0;
        int inPtr = _inputPtr;
        final int end = inPtr + len;
        // [dataformats-binary#863]: move past String first, so that parsing
        //   continues with the following field even if decoding fails
        _inputPtr = end;
        final byte[] inputBuf = _inputBuffer;

        // Let's actually do a tight loop for ASCII first:
        int i;
        while ((i = inputBuf[inPtr]) >= 0) {
            outBuf[outPtr++] = (char) i;
            if (++inPtr == end) {
                return _textBuffer.setCurrentAndReturn(outPtr);
            }
        }

        final int[] codes = UTF8_UNIT_CODES;
        // [dataformats-binary#863]: must not read past end of String; must
        //   validate continuation bytes and decoded code point
        do {
            i = inputBuf[inPtr++] & 0xFF;
            switch (codes[i]) {
            case 0:
                break;
            case 1:
                {
                    if (inPtr >= end) {
                        _reportTruncatedUTF8(2, isName, inPtr, end);
                    }
                    final int d = inputBuf[inPtr++];
                    if ((d & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d, isName, inPtr, end);
                    }
                    // (no overlong check needed: lead bytes 0xC0/0xC1 rejected via `UTF8_UNIT_CODES`)
                    i = ((i & 0x1F) << 6) | (d & 0x3F);
                }
                break;
            case 2:
                {
                    if ((inPtr + 2) > end) {
                        _reportTruncatedUTF8(3, isName, inPtr, end);
                    }
                    final int d1 = inputBuf[inPtr++];
                    if ((d1 & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d1, isName, inPtr, end);
                    }
                    final int d2 = inputBuf[inPtr++];
                    if ((d2 & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d2, isName, inPtr, end);
                    }
                    i = ((i & 0x0F) << 12) | ((d1 & 0x3F) << 6) | (d2 & 0x3F);
                    _verifyUTF8(i, 3, isName, inPtr, end);
                }
                break;
            case 3:
                {
                    if ((inPtr + 3) > end) {
                        _reportTruncatedUTF8(4, isName, inPtr, end);
                    }
                    final int d1 = inputBuf[inPtr++];
                    if ((d1 & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d1, isName, inPtr, end);
                    }
                    final int d2 = inputBuf[inPtr++];
                    if ((d2 & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d2, isName, inPtr, end);
                    }
                    final int d3 = inputBuf[inPtr++];
                    if ((d3 & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d3, isName, inPtr, end);
                    }
                    i = ((i & 0x07) << 18) | ((d1 & 0x3F) << 12)
                            | ((d2 & 0x3F) << 6) | (d3 & 0x3F);
                    _verifyUTF8(i, 4, isName, inPtr, end);
                }
                // note: this is the codepoint value; need to split, too
                i -= 0x10000;
                outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                i = 0xDC00 | (i & 0x3FF);
                break;
            default: // invalid
                _reportInvalidInitial(i, isName, inPtr, end);
            }
            outBuf[outPtr++] = (char) i;
        } while (inPtr < end);
        return _textBuffer.setCurrentAndReturn(outPtr);
    }

    /**
     * @param isName Whether content being decoded is that of a property name
     *   (map key) and not a String value: if so, the explicit
     *   {@code maxStringLength} check is skipped here, as caller validates
     *   against {@code maxNameLength} (and {@code TextBuffer} still validates
     *   against {@code maxStringLength} when key String is constructed);
     *   also used for error reporting
     */
    private final void _finishLongText(final int expLen, final boolean isName)
        throws JacksonException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        int outPtr = 0;
        final int[] codes = UTF8_UNIT_CODES;
        int outEnd = outBuf.length;
        int len = expLen;

        while (--len >= 0) {
            // Check for end-of-input here to report expected/actual length
            // (truncation within multi-byte character gets generic error)
            if (_inputPtr >= _inputEnd) {
                _loadMoreForLongValue(JsonToken.VALUE_STRING, expLen, expLen - len - 1);
            }
            int c = _inputBuffer[_inputPtr++] & 0xFF;
            int code = codes[c];
            if (code == 0 && outPtr < outEnd) {
                outBuf[outPtr++] = (char) c;
                continue;
            }
            if ((len -= code) < 0) {
                _reportTruncatedUTF8(code+1, isName, _inputPtr, _inputPtr);
            }

            switch (code) {
            case 0:
                break;
            case 1: // 2-byte UTF
                {
                    int d = _nextByte();
                    if ((d & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
                    }
                    // (no overlong check needed: lead bytes 0xC0/0xC1 rejected via `UTF8_UNIT_CODES`)
                    c = ((c & 0x1F) << 6) | (d & 0x3F);
                }
                break;
            case 2: // 3-byte UTF
                c = _decodeUTF8_3(c, isName);
                break;
            case 3: // 4-byte UTF
                c = _decodeUTF8_4(c, isName);
                // [dataformats-binary#863]: ensure room before adding first part
                if (outPtr >= outEnd) {
                    outBuf = _textBuffer.finishCurrentSegment();
                    outPtr = 0;
                    outEnd = outBuf.length;
                }
                outBuf[outPtr++] = (char) (0xD800 | (c >> 10));
                c = 0xDC00 | (c & 0x3FF);
                // And let the other char output down below
                break;
            default:
                _reportInvalidInitial(c, isName, _inputPtr, _inputPtr);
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
        // [dataformats-binary#824]: `TextBuffer` only validates length when
        //   finishing a segment or building a `String`/`char[]`, but not for
        //   `getTextBuffer()`, `size()` or `contentsToWriter()`, so check here
        if (!isName) {
            _streamReadConstraints.validateStringLength(_textBuffer.size());
        }
    }

    private final int _decodeUTF8_3(int c1, boolean isName) throws JacksonException
    {
        c1 &= 0x0F;
        int d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
        }
        int c = (c1 << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8(c, 3, isName, _inputPtr, _inputPtr);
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
            _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
        }
        c = ((c & 0x07) << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        d = _nextByte();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName, _inputPtr, _inputPtr);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8(c, 4, isName, _inputPtr, _inputPtr);
        return c - 0x10000;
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

    /*
    /**********************************************************************
    /* Low-level reading: buffer reload
    /**********************************************************************
     */

    protected final boolean loadMore() throws JacksonException
    {
        if (_inputStream != null) {
            _currInputProcessed += _inputEnd;
            _streamReadConstraints.validateDocumentLength(_currInputProcessed);

            int count;
            try {
                count = _inputStream.read(_inputBuffer, 0, _inputBuffer.length);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (count > 0) {
                _currentEndOffset = _streamReadContext.adjustEnd(_inputEnd);
                _inputPtr = 0;
                _inputEnd = count;
                return true;
            }
            // End of input
            _closeInput();
            // Should never return 0, so let's fail
            if (count == 0) {
                _reportBadInputStream(_inputBuffer.length);
            }
        }
        return false;
    }

    protected final void loadMoreGuaranteed() throws JacksonException {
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
        int ptr = _inputPtr;
        int amount = _inputEnd - ptr;

        if (ptr > 0) {
            _currInputProcessed += ptr;
            _streamReadConstraints.validateDocumentLength(_currInputProcessed);
            if (amount > 0) {
                System.arraycopy(_inputBuffer, ptr, _inputBuffer, 0, amount);
            }
            _currentEndOffset = _streamReadContext.adjustEnd(ptr);
        }
        _inputPtr = 0;
        _inputEnd = amount;
        while (_inputEnd < minAvailable) {
            final int toRead = _inputBuffer.length - _inputEnd;
            int count;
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
                throw _constructReadException("Needed to read "+minAvailable+" bytes, missed "+(minAvailable - _inputEnd)+" before end-of-input");
            }
            _inputEnd += count;
        }
    }

    /*
    /**********************************************************************
    /* Low-level reading: other
    /**********************************************************************
     */

    protected ByteArrayBuilder _getByteArrayBuilder() {
        if (_byteArrayBuilder == null) {
            _byteArrayBuilder = new ByteArrayBuilder();
        } else {
            _byteArrayBuilder.reset();
        }
        return _byteArrayBuilder;
    }

    @Override
    protected void _handleEOF() throws StreamReadException {
        if (!_streamReadContext.inRoot()) {
            String marker = _streamReadContext.inArray() ? "Array" : "Object";
            _reportInvalidEOF(String.format(
                    ": expected close marker for %s (start marker at %s)",
                    marker,
                    _streamReadContext.startLocation(
                            _ioContext.contentReference(), _currInputProcessed)),
                    null);
        }
    }

    /*
    /**********************************************************************
    /* Helper methods, skipping
    /**********************************************************************
     */

    protected void _skipBytes(int len) throws JacksonException
    {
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

    protected void _skipVInt() throws JacksonException
    {
        int ptr = _inputPtr;
        if ((ptr + 10) > _inputEnd) {
            _skipVIntSlow();
            return;
        }
        final byte[] buf = _inputBuffer;
        // inline checks for first 4 bytes
        if ((buf[ptr++] >= 0) || (buf[ptr++] >= 0) || (buf[ptr++] >= 0) || (buf[ptr++] >= 0)) {
            _inputPtr = ptr;
            return;
        }
        // but loop beyond
        for (int end = ptr+6; ptr < end; ++ptr) {
            if (buf[ptr] >= 0) {
                _inputPtr = ptr+1;
                return;
            }
        }
        _reportTooLongVInt(buf[ptr-1]);
    }

    protected void _skipVIntSlow() throws JacksonException
    {
        for (int i = 0; i < 10; ++i) {
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++];
            if (ch >= 0) {
                return;
            }
        }
        _reportTooLongVInt(_inputBuffer[_inputPtr-1]);
    }

    /*
    /**********************************************************************
    /* Helper methods, decoding
    /**********************************************************************
     */

    private int _decodeVInt() throws JacksonException
    {
        int ptr = _inputPtr;
        // 5 x 7 = 35 bits -> all we need is 32
        if ((ptr + 5) > _inputEnd) {
            return _decodeVIntSlow();
        }

        final byte[] buf = _inputBuffer;
        int v = buf[ptr++];

        if (v < 0) { // keep going
            v &= 0x7F;
            // Tag VInts guaranteed to stay in 32 bits, i.e. no more than 5 bytes
            int ch = buf[ptr++];
            if (ch < 0) {
                v |= ((ch & 0x7F) << 7);
                ch = buf[ptr++];
                if (ch < 0) {
                    v |= ((ch & 0x7F) << 14);
                    ch = buf[ptr++];
                    if (ch < 0) {
                        v |= ((ch & 0x7F) << 21);

                        // and now the last byte; at most 4 bits
                        int last = buf[ptr++] & 0xFF;

                        if (last > 0x1F) { // should have at most 5 one bits
                            _inputPtr = ptr;
                            _reportTooLongVInt(last);
                        }
                        v |= (last << 28);
                    } else {
                        v |= (ch << 21);
                    }
                } else {
                    v |= (ch << 14);
                }
            } else {
                v |= (ch << 7);
            }
        }
        _inputPtr = ptr;
        return v;
    }

    // Similar to '_decodeVInt()', but also ensure that no
    // negative values allowed
    private int _decodeLength() throws JacksonException
    {
        int ptr = _inputPtr;

        if ((ptr + 5) > _inputEnd) {
            int v = _decodeVIntSlow();
            if (v < 0) {
                _reportInvalidLength(v);
            }
            return v;
        }

        final byte[] buf = _inputBuffer;
        int v = buf[ptr++];

        if (v < 0) { // keep going
            v &= 0x7F;
            // Tag VInts guaranteed to stay in 32 bits, i.e. no more than 5 bytes
            int ch = buf[ptr++];
            if (ch < 0) {
                v |= ((ch & 0x7F) << 7);
                ch = buf[ptr++];
                if (ch < 0) {
                    v |= ((ch & 0x7F) << 14);
                    ch = buf[ptr++];
                    if (ch < 0) {
                        v |= ((ch & 0x7F) << 21);

                        // and now the last byte; at most 4 bits
                        int last = buf[ptr++] & 0xFF;

                        if (last > 0x0F) {
                            _inputPtr = ptr;
                            _reportTooLongVInt(last);
                        }
                        v |= (last << 28);
                    } else {
                        v |= (ch << 21);
                    }
                } else {
                    v |= (ch << 14);
                }
            } else {
                v |= (ch << 7);
            }
        }
        _inputPtr = ptr;
        if (v < 0) {
            _reportInvalidLength(v);
        }
        return v;
    }

    protected int _decodeVIntSlow() throws JacksonException
    {
        int v = 0;
        int shift = 0;

        while (true) {
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++];
            if (shift >= 28) { // must end
                ch &= 0xFF;
                if (ch > 0x0F) { // should have at most 4 one bits
                    _reportTooLongVInt(ch);
                }
            }
            if (ch >= 0) {
                return v | (ch << shift);
            }
            v |= ((ch & 0x7f) << shift);
            shift += 7;
        }
    }

    private long _decodeVLong() throws JacksonException
    {
        // 10 x 7 = 70 bits -> all we need is 64
        if ((_inputPtr + 10) > _inputEnd) {
            return _decodeVLongSlow();
        }
        final byte[] buf = _inputBuffer;

        // First things first: can start by accumulating as int, first 4 bytes

        int v = buf[_inputPtr++];
        if (v >= 0) {
            return v;
        }
        v &= 0x7F;
        int ch = buf[_inputPtr++];
        if (ch >= 0) {
            return v | (ch << 7);
        }
        v |= ((ch & 0x7F) << 7);
        ch = buf[_inputPtr++];
        if (ch >= 0) {
            return v | (ch << 14);
        }
        v |= ((ch & 0x7F) << 14);
        ch = buf[_inputPtr++];
        if (ch >= 0) {
            return v | (ch << 21);
        }
        v |= ((ch & 0x7F) << 21);

        // 4 bytes gotten. How about 4 more?
        long l = (long) v;

        v = buf[_inputPtr++];
        if (v >= 0) {
            return (((long) v) << 28) | l;
        }
        v &= 0x7F;
        ch = buf[_inputPtr++];
        if (ch >= 0) {
            long l2 = (v | (ch << 7));
            return (l2 << 28) | l;
        }
        v |= ((ch & 0x7F) << 7);
        ch = buf[_inputPtr++];
        if (ch >= 0) {
            long l2 = (v | (ch << 14));
            return (l2 << 28) | l;
        }
        v |= ((ch & 0x7F) << 14);
        ch = buf[_inputPtr++];
        if (ch >= 0) {
            long l2 = (v | (ch << 21));
            return (l2 << 28) | l;
        }
        v |= ((ch & 0x7F) << 21);

        // So far so good. Possibly 2 more bytes to get and we are done
        l |= (((long) v) << 28);

        v = buf[_inputPtr++];
        if (v >= 0) {
            return (((long) v) << 56) | l;
        }
        v &= 0x7F;
        ch = buf[_inputPtr++] & 0xFF;
        if (ch > 0x1) { // error; should have at most 1 bit at the last value
            _reportTooLongVInt(ch);
        }
        v |= ((ch & 0x7F) << 7);

        return (((long) v) << 56) | l;
    }

    protected long _decodeVLongSlow() throws JacksonException
    {
        // since only called rarely, no need to optimize int vs long
        long v = 0;
        int shift = 0;

        while (true) {
            if (_inputPtr >= _inputEnd) {
                loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++];
            if (shift >= 63) { // must end
                ch &= 0xFF;
                if (ch > 0x1) { // at most a single bit here
                    _reportTooLongVLong(ch);
                }
            }
            if (ch >= 0) {
                long l = (long) ch;
                return v | (l << shift);
            }
            ch &= 0x7F;
            long l = (long) ch;
            v |= (l << shift);
            shift += 7;
        }
    }

    protected final int _decode32Bits() throws JacksonException {
        int ptr = _inputPtr;
        if ((ptr + 3) >= _inputEnd) {
            return _slow32();
        }
        final byte[] b = _inputBuffer;
        // protobuf fixed32 is little-endian
        final int v = _VARHANDLE_AVAILABLE
                ? ProtobufVarHandleUtil.getIntLE(b, ptr)
                : ByteArrayUtil.getIntLE(b, ptr);
        _inputPtr = ptr+4;
        return v;
    }

    protected final int _slow32() throws JacksonException {
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        int v = _inputBuffer[_inputPtr++] & 0xFF;
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        v |= ((_inputBuffer[_inputPtr++] & 0xFF) << 8);
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        v |= ((_inputBuffer[_inputPtr++] & 0xFF) << 16);
        if (_inputPtr >= _inputEnd) {
            loadMoreGuaranteed();
        }
        return v | (_inputBuffer[_inputPtr++] << 24); // sign will shift away
    }

    protected final long _decode64Bits() throws JacksonException {
        int ptr = _inputPtr;
        if ((ptr + 7) >= _inputEnd) {
            return _slow64();
        }
        final byte[] b = _inputBuffer;
        // protobuf fixed64 is little-endian
        final long v = _VARHANDLE_AVAILABLE
                ? ProtobufVarHandleUtil.getLongLE(b, ptr)
                : ByteArrayUtil.getLongLE(b, ptr);
        _inputPtr = ptr+8;
        return v;
    }

    protected final long _slow64() throws JacksonException {
        return _long(_decode32Bits(), _decode32Bits());
    }

    protected final static long _long(int i1, int i2)
    {
        // important: LSB all the way, hence:
        long high = i2;
        high <<= 32;
        long low = i1;
        low = (low << 32) >>> 32;
        return high | low;
    }

    /*
    /**********************************************************************
    /* Helper methods, error reporting
    /**********************************************************************
     */

    private void _reportErrorF(String format, Object... args) throws StreamReadException {
        throw _constructReadException(String.format(format, args));
    }

    private void _reportIncompatibleType(ProtobufField field, int wireType) throws StreamReadException
    {
        throw _constructReadException(String.format
                ("Incompatible wire type (0x%x) for field '%s': not valid for field of type %s (expected 0x%x)",
                        wireType, field.name, field.type, field.type.getWireType()));
    }

    private void _reportInvalidLength(int len) throws StreamReadException {
        throw _constructReadException("Invalid length (%d): must be positive number", len);
    }

    private void _reportTooLongVInt(int fifth) throws StreamReadException {
        throw _constructReadException("Too long tag VInt: fifth byte 0x%x", fifth);
    }

    private void _reportTooLongVLong(int fifth) throws StreamReadException {
        throw _constructReadException("Too long tag VLong: tenth byte 0x%x", fifth);
    }

    // [dataformats-binary#863]: Decoded code point must use the shortest form,
    //   must not be a surrogate and must be at most U+10FFFF (RFC 3629).
    //   No check needed for 2-byte sequences: overlong lead bytes 0xC0/0xC1
    //   are rejected via `UTF8_UNIT_CODES`.
    private void _verifyUTF8(int ch, int byteCount, boolean isName,
            int errorPtr, int resumePtr) throws StreamReadException
    {
        final String problem;
        if (byteCount == 3) {
            if (ch >= 0x800) {
                if (ch < 0xD800 || ch > 0xDFFF) {
                    return;
                }
                problem = "Illegal surrogate character 0x"+Integer.toHexString(ch);
            } else {
                problem = "overlong 3-byte encoding of 0x"+Integer.toHexString(ch);
            }
        } else {
            if (ch >= 0x10000) {
                if (ch <= Character.MAX_CODE_POINT) {
                    return;
                }
                problem = "code point 0x"+Integer.toHexString(ch)+" beyond U+10FFFF";
            } else {
                problem = "overlong 4-byte encoding of 0x"+Integer.toHexString(ch);
            }
        }
        _reportInvalidUTF8(problem, isName, errorPtr, resumePtr);
    }

    private void _reportTruncatedUTF8(int byteCount, boolean isName,
            int errorPtr, int resumePtr) throws StreamReadException {
        _reportInvalidUTF8("truncated "+byteCount+"-byte sequence at end of text",
                isName, errorPtr, resumePtr);
    }

    private void _reportInvalidInitial(int b, boolean isName,
            int errorPtr, int resumePtr) throws StreamReadException {
        _reportInvalidUTF8("unexpected byte 0x"+Integer.toHexString(b & 0xFF),
                isName, errorPtr, resumePtr);
    }

    private void _reportInvalidContinuation(int b, boolean isName,
            int errorPtr, int resumePtr) throws StreamReadException {
        _reportInvalidUTF8("bad continuation byte 0x"+Integer.toHexString(b & 0xFF),
                isName, errorPtr, resumePtr);
    }

    // [dataformats-binary#863]: `errorPtr` is input position to report;
    //   `resumePtr` position to leave parser at (to allow continuing after
    //   failure, when known)
    private void _reportInvalidUTF8(String problem, boolean isName,
            int errorPtr, int resumePtr) throws StreamReadException
    {
        _inputPtr = errorPtr;
        StreamReadException e = _constructReadException(isName
                ? ("Invalid UTF-8 in Object property name: "+problem)
                : ("Invalid UTF-8: "+problem));
        _inputPtr = resumePtr;
        throw e;
    }
}
