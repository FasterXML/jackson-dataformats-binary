package tools.jackson.dataformat.smile;

import static tools.jackson.dataformat.smile.SmileConstants.BYTE_MARKER_END_OF_STRING;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import tools.jackson.core.*;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.sym.ByteQuadsCanonicalizer;
import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.ByteArrayBuilder;

public class SmileParser extends SmileParserBase
{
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
     * Type byte of the current token (as in)
     */
    protected int _typeAsInt;

    /**
     * Flag that indicates that the current token has not yet
     * been fully processed, and needs to be finished for
     * some access (or skipped to obtain the next token)
     */
    protected boolean _tokenIncomplete = false;

    /**
     * If declared length of current (number) token failed validation, the
     * failure (to rethrow on any further access), and declared length
     * (for skipping content to get to the next token).
     */
    private StreamConstraintsException _numberLengthFailure;
    private int _failedNumberByteLength;

    /*
    /**********************************************************************
    /* Life-cycle
    /**********************************************************************
     */

    public SmileParser(ObjectReadContext readCtxt, IOContext ctxt,
            int parserFeatures, int smileFeatures,
            ByteQuadsCanonicalizer sym,
            InputStream in, byte[] inputBuffer, int start, int end,
            boolean bufferRecyclable)
    {
        super(readCtxt, ctxt, parserFeatures, smileFeatures, sym);
        _inputStream = in;
        _inputBuffer = inputBuffer;
        _inputPtr = start;
        _inputEnd = end;
        // [dataformats-binary#831]: need to offset start, for correct locations
        _currInputProcessed = -start;
        _bufferRecyclable = bufferRecyclable;
    }

    /**
     * Helper method called when it looks like input might contain the signature;
     * and it is necessary to detect and handle signature to get configuration
     * information it might have.
     *
     * @return True if valid signature was found and handled; false if not
     */
    protected boolean handleSignature(boolean consumeFirstByte, boolean throwException)
        throws JacksonException
    {
        if (consumeFirstByte) {
            ++_inputPtr;
        }
        byte b = _nextByteGuaranteed();
        if (b != SmileConstants.HEADER_BYTE_2) {
            if (throwException) {
                throw _constructReadException(
"Malformed content: signature not valid, starts with 0x3A but followed by 0x%02X, not 0x29",
b & 0xFF);
            }
            return false;
        }
        b = _nextByteGuaranteed();
        if (b != SmileConstants.HEADER_BYTE_3) {
            if (throwException) {
                throw _constructReadException(
"Malformed content: signature not valid, starts with 0x3A, 0x29, but followed by 0x%02X, not 0xA",
b & 0xFF);
            }
            return false;
        }
        // Good enough; just need version info from 4th byte...
        int ch = _nextByteGuaranteed();
        int versionBits = (ch >> 4) & 0x0F;
        // but failure with version number is fatal, can not ignore
        if (versionBits != SmileConstants.HEADER_VERSION_0) {
            throw _constructReadException(
"Header version number bits (0x%X) indicate unrecognized version; only 0x0 handled by parser",
versionBits);
        }

        // can avoid tracking names, if explicitly disabled
        if ((ch & SmileConstants.HEADER_BIT_HAS_SHARED_NAMES) == 0) {
            _seenNames = null;
            _seenNameCount = -1;
        }
        // conversely, shared string values must be explicitly enabled
        if ((ch & SmileConstants.HEADER_BIT_HAS_SHARED_STRING_VALUES) != 0) {
            _seenStringValues = NO_STRINGS;
            _seenStringValueCount = 0;
        }
        _mayContainRawBinary = ((ch & SmileConstants.HEADER_BIT_HAS_RAW_BINARY) != 0);
        return true;
    }

    /*
    /**********************************************************************
    /* Implementations for JsonParser/ParserBase
    /**********************************************************************
     */

    @Override
    public int releaseBuffered(OutputStream out) throws JacksonException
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

    /*
    /**********************************************************************
    /* Low-level reading, other
    /**********************************************************************
     */

    private final byte _nextByteGuaranteed() throws JacksonException
    {
        int ptr = _inputPtr;
        if (ptr < _inputEnd) {
            byte b = _inputBuffer[ptr];
            _inputPtr = ptr+1;
            return b;
        }
        _loadMoreGuaranteed();
        return _inputBuffer[_inputPtr++];
    }

    protected final void _loadMoreGuaranteed() throws JacksonException {
        if (!_loadMore()) {
            _reportInvalidEOF();
        }
    }

    protected final boolean _loadMore() throws JacksonException
    {
        //_currInputRowStart -= _inputEnd;

        if (_inputStream != null) {
            int count;
            try {
                count = _inputStream.read(_inputBuffer, 0, _inputBuffer.length);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            _currInputProcessed += _inputEnd;
            _streamReadConstraints.validateDocumentLength(_currInputProcessed);
            _inputPtr = 0;
            if (count > 0) {
                _inputEnd = count;
                return true;
            }
            // important: move pointer to same as end, to keep location accurate
            _inputEnd = 0;
            // End of input
            _closeInput();
            // Should never return 0, so let's fail
            if (count == 0) {
                _reportBadInputStream(_inputBuffer.length);
            }
        }
        return false;
    }

    /**
     * Helper method that will try to load at least specified number bytes in
     * input buffer, possible moving existing data around if necessary.
     * Exception throws if not enough content can be read.
     *
     * @param minAvailable Minimum number of bytes we absolutely need
     *
     * @throws JacksonException if read failed, either due to I/O issue or because not
     *    enough content could be read before end-of-input.
     */
    protected final void _loadToHaveAtLeast(int minAvailable) throws JacksonException
    {
        // No input stream, no leading (either we are closed, or have non-stream input source)
        if (_inputStream == null) {
            throw _constructReadException(
"Needed to read %d bytes, reached end-of-input", minAvailable);
        }
        int missing = _tryToLoadToHaveAtLeast(minAvailable);
        if (missing > 0) {
            throw _constructReadException(
"Needed to read %d bytes, only got %d before end-of-input", minAvailable, minAvailable - missing);
        }
    }

    /**
     * Helper method that will try to load at least specified number bytes in
     * input buffer, possible moving existing data around if necessary.
     *
     * @return Number of bytes that were missing, if any; {@code 0} for successful
     *    read
     */
    protected final int _tryToLoadToHaveAtLeast(int minAvailable) throws JacksonException
    {
        if (_inputStream == null) {
            return minAvailable;
        }
        // Need to move remaining data in front?
        int amount = _inputEnd - _inputPtr;
        _currInputProcessed += _inputPtr;
        _streamReadConstraints.validateDocumentLength(_currInputProcessed);
        if (amount > 0 && _inputPtr > 0) {
            //_currInputRowStart -= _inputPtr;
            System.arraycopy(_inputBuffer, _inputPtr, _inputBuffer, 0, amount);
            _inputEnd = amount;
        } else {
            _inputEnd = 0;
        }
        _inputPtr = 0;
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
                return minAvailable - _inputEnd;
            }
            _inputEnd += count;
        }
        return 0;
    }

    @Override
    protected void _closeInput()
    {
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
    /* Overridden methods
    /**********************************************************************
     */

    @Override
    public boolean hasStringCharacters()
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            // yes; is or can be made available efficiently as char[]
            return _textBuffer.hasTextAsCharacters();
        }
        // other types, no benefit from accessing as char[]
        return false;
    }

    /**
     * Method called to release internal buffers owned by the base
     * reader. This may be called along with {@link #_closeInput} (for
     * example, when explicitly closing this reader instance), or
     * separately (if need be).
     */
    @Override
    protected void _releaseBuffers2()
    {
        if (_bufferRecyclable) {
            byte[] buf = _inputBuffer;
            if (buf != null) {
                _inputBuffer = null;
                _ioContext.releaseReadIOBuffer(buf);
            }
        }
    }

    /*
    /**********************************************************************
    /* JsonParser impl: generic traversal
    /**********************************************************************
     */

    @Override
    public JsonToken nextToken() throws JacksonException
    {
        _numTypesValid = NR_UNKNOWN;
        // For longer tokens (text, binary), we'll only read when requested
        if (_tokenIncomplete) {
            _skipIncomplete();
        }
        _tokenInputTotal = _currInputProcessed + _inputPtr;
        // also: clear any data retained so far
        _binaryValue = null;
        // Two main modes: values, and property names.
        final boolean inObject = _streamReadContext.inObject();
        if ((_currToken != JsonToken.PROPERTY_NAME) && inObject) {
            JsonToken t = _handlePropertyName();
            if (t == JsonToken.PROPERTY_NAME) {
                _streamReadContext.valueRead();
            }
            return _updateToken(t);
        }
        if (_inputPtr >= _inputEnd) {
            if (!_loadMore()) {
            	return _eofAsNextToken();
            }
        }
        final int ch = _inputBuffer[_inputPtr++] & 0xFF;
        _typeAsInt = ch;
        // 17-Feb-2026, tatu: [dataformats-binary#674] Need to update context index
        //   for non-Object contexts (Array, root)
        //   NOTE: should we worry about end markers etc?
        if (!inObject) {
            _streamReadContext.valueRead();
        }
        switch (ch >> 5) {
        case 0: // short shared string value reference
            if (ch != 0) { // 0x0 is invalid
                return _handleSharedString(ch-1);
            }
            break;

        case 1: // simple literals, numbers
            {
                int typeBits = ch & 0x1F;
                if (typeBits < 4) {
                    switch (typeBits) {
                    case 0x00:
                        _textBuffer.resetWithEmpty();
                        return _updateToken(JsonToken.VALUE_STRING);
                    case 0x01:
                        return _updateToken(JsonToken.VALUE_NULL);
                    case 0x02: // false
                        return _updateToken(JsonToken.VALUE_FALSE);
                    default: // 0x03 == true
                        return _updateToken(JsonToken.VALUE_TRUE);
                    }
                }
                if (typeBits == 4) {
                    _finishInt();
                    return _updateToken(JsonToken.VALUE_NUMBER_INT);
                }
                // next 3 bytes define subtype
                if (typeBits <= 6) { // VInt (zigzag), BigInteger
                    _tokenIncomplete = true;
                    return _updateToken(JsonToken.VALUE_NUMBER_INT);
                }
                if (typeBits < 11 && typeBits != 7) { // floating-point
                    _tokenIncomplete = true;
                    return _updateToken(JsonToken.VALUE_NUMBER_FLOAT);
                }
                if (typeBits == 0x1A) { // == 0x3A == ':' -> possibly header signature for next chunk?
                    if (handleSignature(false, false)) {
                        // Ok, now; end-marker and header both imply doc boundary and a
                        // 'null token'; but if both are seen, they are collapsed.
                        // We can check this by looking at current token; if it's null,
                        // need to get non-null token
                        // 30-Mar-2021, tatu: [dataformats-binary#268] Let's verify we
                        //    handle repeated back-to-back headers separately
                        if (_currToken == null) {
                            return _nextAfterHeader();
                        }
                        return _updateTokenToNull();
                    }
                    throw _constructReadException("Unrecognized token byte 0x3A (malformed segment header?");
            	}
            }
            // and everything else is reserved, for now
            break;
        case 2: // tiny ASCII
            // fall through
        case 3: // short ASCII
            // fall through
        case 4: // tiny Unicode
            // fall through
        case 5: // short Unicode
            // No need to decode, unless we have to keep track of back-references (for shared string values)
            if (_seenStringValueCount >= 0) { // shared text values enabled
                return _addSeenStringValue();
            }
            _tokenIncomplete = true;
            return _updateToken(JsonToken.VALUE_STRING);
        case 6: // small integers; zigzag encoded
            _numberInt = SmileUtil.zigzagDecode(ch & 0x1F);
            _numTypesValid = NR_INT;
            _numberType = NumberType.INT;
            return _updateToken(JsonToken.VALUE_NUMBER_INT);
        case 7: // binary/long-text/long-shared/start-end-markers
            switch (ch & 0x1F) {
            case 0x00: // long variable length ASCII
            case 0x04: // long variable length unicode
                _tokenIncomplete = true;
                return _updateToken(JsonToken.VALUE_STRING);
            case 0x08: // binary, 7-bit (0xE8)
                _tokenIncomplete = true;
                return _updateToken(JsonToken.VALUE_EMBEDDED_OBJECT);
            case 0x0C: // long shared string (0xEC)
            case 0x0D:
            case 0x0E:
            case 0x0F:
                if (_inputPtr >= _inputEnd) {
                    _loadMoreGuaranteed();
                }
                return _handleSharedString(((ch & 0x3) << 8) + (_inputBuffer[_inputPtr++] & 0xFF));
            case 0x18: // START_ARRAY
                createChildArrayContext(-1, -1);
                return _updateToken(JsonToken.START_ARRAY);
            case 0x19: // END_ARRAY
                if (!_streamReadContext.inArray()) {
                    _reportMismatchedEndMarker(']', '}');
                }
                _streamReadContext = _streamReadContext.getParent();
                return _updateToken(JsonToken.END_ARRAY);
            case 0x1A: // START_OBJECT
                createChildObjectContext(-1, -1);
                return _updateToken(JsonToken.START_OBJECT);
            case 0x1B: // not used in this mode; would be END_OBJECT
                throw _constructReadException("Invalid type marker byte 0xFB in value mode (would be END_OBJECT in key mode)");
            case 0x1D: // binary, raw
                _tokenIncomplete = true;
                return _updateToken(JsonToken.VALUE_EMBEDDED_OBJECT);
            case 0x1F: // 0xFF, end of content
                return _updateTokenToNull();
            }
            break;
        }
        // If we get this far, type byte is corrupt
        return _reportUnknownValueTypeToken(ch);
    }

    // should we change description based on reserved vs illegal? (special cases
    // of null bytes etc)
    private JsonToken _reportUnknownValueTypeToken(int ch) throws JacksonException {
        throw _constructReadException("Invalid type marker byte 0x%02X for expected value token",
                ch & 0xFF);
    }

    // Helper method called in situations where Smile Header was encountered
    // and "current token" is `null`. This can occur both right after document-end
    // marker (normal situation) and immediately at the beginning of document
    // (repeated header markers). Normally we'll want to find the real next token
    // but will not want to do infinite recursion for abnormal case of a very long
    // sequence of repeated header markers. To guard against that, only call
    // recursively if we know next token cannot be header; checking that is simple
    // enough
    private JsonToken _nextAfterHeader() throws JacksonException
    {
        if ((_inputPtr < _inputEnd) || _loadMore()) {
            if (_inputBuffer[_inputPtr] == SmileConstants.HEADER_BYTE_1) {
                // danger zone; just set and return null token
                return _updateTokenToNull();
            }
        }
        // Otherwise safe enough to do recursion
        return nextToken();
    }

    private final JsonToken _handleSharedString(int index) throws JacksonException
    {
        if (index >= _seenStringValueCount) {
            _reportInvalidSharedStringValue(index);
        }
        _textBuffer.resetWithString(_seenStringValues[index]);
        return _updateToken(JsonToken.VALUE_STRING);
    }

    private final JsonToken _addSeenStringValue() throws JacksonException
    {
        _finishToken();
        String v = _textBuffer.contentsAsString();
        if (_seenStringValueCount < _seenStringValues.length) {
            // !!! TODO: actually only store char[], first time around?
            _seenStringValues[_seenStringValueCount++] = v;
        } else {
            _expandSeenStringValues(v);
        }
        return _updateToken(JsonToken.VALUE_STRING);
    }

    private final void _expandSeenStringValues(String newText)
    {
        String[] oldShared = _seenStringValues;
        int len = oldShared.length;
        String[] newShared;
        if (len == 0) {
            newShared = new String[DEFAULT_STRING_VALUE_BUFFER_LENGTH];
        } else if (len == SmileConstants.MAX_SHARED_STRING_VALUES) { // too many? Just flush...
           newShared = oldShared;
           _seenStringValueCount = 0; // could also clear, but let's not yet bother
        } else {
            int newSize = (len == DEFAULT_STRING_VALUE_BUFFER_LENGTH) ? 256 : SmileConstants.MAX_SHARED_STRING_VALUES;
            newShared = Arrays.copyOf(oldShared, newSize);
        }
        _seenStringValues = newShared;
        _seenStringValues[_seenStringValueCount++] = newText;
    }

    /**
     * Method for forcing full read of current token, even if it might otherwise
     * only be read if data is accessed via {@link #getString} and similar methods.
     */
    @Override
    public void finishToken()
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
    }

    /*
    /**********************************************************************
    /* Optimized traversal: property names
    /**********************************************************************
     */

    // Not (yet?) overridden, as of 2.6
    /*
    public boolean hasTokenId(int id) {
        return super.hasTokenId(id);
    }
    */

    //public boolean isExpectedStartArrayToken() { return currentToken() == JsonToken.START_ARRAY; }

    //public boolean isExpectedStartObjectToken() { return currentToken() == JsonToken.START_OBJECT; }

    @Override
    public String nextName() throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting a property name, if not offline:
        if ((_currToken == JsonToken.PROPERTY_NAME) || !_streamReadContext.inObject()) {
            // otherwise just fall back to default handling; should occur rarely
            return (nextToken() == JsonToken.PROPERTY_NAME) ? currentName() : null;
        }
        if (_tokenIncomplete) {
            _skipIncomplete();
        }
        // first, clear up state
        _numTypesValid = NR_UNKNOWN;
        _tokenInputTotal = _currInputProcessed + _inputPtr;
        _binaryValue = null;

        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        // is this needed?
        _typeAsInt = ch;
        // [dataformats-binary#674] Update context index for property entries
        //   (but not for END_OBJECT marker 0xFB)
        if (ch != 0xFB) {
            _streamReadContext.valueRead();
        }
        switch (ch >> 6) {
        case 0: // misc, including end marker
            switch (ch) {
            case 0x20: // empty String as name, legal if unusual
                _streamReadContext.setCurrentName("");
                _updateToken(JsonToken.PROPERTY_NAME);
                return "";
            case 0x30: // long shared
            case 0x31:
            case 0x32:
            case 0x33:
                if (_inputPtr >= _inputEnd) {
                    _loadMoreGuaranteed();
                }
                {
                    int index = ((ch & 0x3) << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
                    if (index >= _seenNameCount) {
                        _reportInvalidSharedName(index);
                    }
                    String name = _seenNames[index];
                    _streamReadContext.setCurrentName(name);
                    _updateToken(JsonToken.PROPERTY_NAME);
                    return name;
                }
            case 0x34: // long ASCII/Unicode name
                _handleLongFieldName();
                _updateToken(JsonToken.PROPERTY_NAME);
                return currentName();
            }
            break;
        case 1: // short shared, can fully process
            {
                int index = (ch & 0x3F);
                if (index >= _seenNameCount) {
                    _reportInvalidSharedName(index);
                }
                String name = _seenNames[index];
                _streamReadContext.setCurrentName(name);
                _updateToken(JsonToken.PROPERTY_NAME);
                return name;
            }
        case 2: // short ASCII
            {
                final int len = 1 + (ch & 0x3f);
                final String name = _findOrDecodeShortAsciiName(len);
                if (_seenNames != null) {
                    if (_seenNameCount >= _seenNames.length) {
                        _seenNames = _expandSeenNames(_seenNames);
                    }
                    _seenNames[_seenNameCount++] = name;
                }
                _streamReadContext.setCurrentName(name);
                _updateToken(JsonToken.PROPERTY_NAME);
                return name;
            }
        case 3: // short Unicode
            // all valid, except for 0xFF
            ch &= 0x3F;
            {
                if (ch > 0x37) {
                    if (ch == 0x3B) {
                        // Must be in Object context, no need to check
                        _streamReadContext = _streamReadContext.getParent();
                        _updateToken(JsonToken.END_OBJECT);
                        return null;
                    }
                } else {
                    final int len = ch + 2; // values from 2 to 57...
                    final String name = _findOrDecodeShortUnicodeName(len);
                    if (_seenNames != null) {
                        if (_seenNameCount >= _seenNames.length) {
                         _seenNames = _expandSeenNames(_seenNames);
                        }
                        _seenNames[_seenNameCount++] = name;
                    }
                    _streamReadContext.setCurrentName(name);
                    _updateToken(JsonToken.PROPERTY_NAME);
                    return name;
                }
            }
            break;
        }
        // Other byte values are illegal
        throw _constructReadException(
"Invalid type marker byte 0x%02X for expected property name (or END_OBJECT marker)",
_typeAsInt);
    }

    @Override
    public boolean nextName(SerializableString str) throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting a property name, so handle that first:
        if (_currToken != JsonToken.PROPERTY_NAME && _streamReadContext.inObject()) {
            // first, clear up state
            _numTypesValid = NR_UNKNOWN;
            if (_tokenIncomplete) {
                _skipIncomplete();
            }
            _tokenInputTotal = _currInputProcessed + _inputPtr;
            _binaryValue = null;

            // Must compare raw UTF-8 bytes: Smile has no escaping, so JSON-quoted
            // bytes (`asQuotedUTF8()`) would falsely match a name containing the
            // escaped form (like `a\"b` for `a"b`)
            byte[] nameBytes = str.asUnquotedUTF8();
            final int byteLen = nameBytes.length;
            // NOTE: [dataformats-binary#726] `maxNameLength` deliberately NOT
            //   enforced by the fast path below: length matched is that of the
            //   name caller asked for, so it is not attacker-controlled. Note
            //   too that the "long name" encoding (0x34) is not handled here at
            //   all, but falls through to `nextToken()` -> `_handleFieldName()`,
            //   which does enforce the limit
            // need room for type byte, name bytes, possibly end marker, so:
            if ((_inputPtr + byteLen + 1) < _inputEnd) { // maybe...
                int ptr = _inputPtr;
                int ch = _inputBuffer[ptr++] & 0xFF;

                _typeAsInt = ch;
                main_switch:
                switch (ch >> 6) {
                case 0: // misc, including end marker
                    switch (ch) {
                    case 0x20: // empty String as name, legal if unusual
                        _updateToken(JsonToken.PROPERTY_NAME);
                        _inputPtr = ptr;
                        _streamReadContext.setCurrentName("");
                        _streamReadContext.valueRead(); // [dataformats-binary#674]
                        return (byteLen == 0);
                    case 0x30: // long shared
                    case 0x31:
                    case 0x32:
                    case 0x33:
                        {
                            int index = ((ch & 0x3) << 8) + (_inputBuffer[ptr++] & 0xFF);
                            if (index >= _seenNameCount) {
                                _reportInvalidSharedName(index);
                            }
                            final String name = _seenNames[index]; // lgtm [java/dereferenced-value-may-be-null]
                            _streamReadContext.setCurrentName(name);
                            _inputPtr = ptr;
                            _updateToken(JsonToken.PROPERTY_NAME);
                            _streamReadContext.valueRead(); // [dataformats-binary#674]
                            return name.equals(str.getValue());
                        }
                    //case 0x34: // long ASCII/Unicode name; let's not even try...
                    }
                    break;
                case 1: // short shared, can fully process
                    {
                        int index = (ch & 0x3F);
                        if (index >= _seenNameCount) {
                            _reportInvalidSharedName(index);
                        }
                        final String name = _seenNames[index]; // lgtm [java/dereferenced-value-may-be-null]
                        _streamReadContext.setCurrentName(name);
                        _inputPtr = ptr;
                        _updateToken(JsonToken.PROPERTY_NAME);
                        _streamReadContext.valueRead(); // [dataformats-binary#674]
                        return name.equals(str.getValue());
                    }
                case 2: // short ASCII
                    {
                        int len = 1 + (ch & 0x3f);
                        // [dataformats-binary#885]: can only match ASCII names here
                        //   (UTF-8 byte length same as char length); otherwise fall
                        //   back to regular handling, which validates ASCII-ness
                        if (len == byteLen && byteLen == str.charLength()) {
                            for (int i = 0; i < len; ++i) {
                                if (nameBytes[i] != _inputBuffer[ptr+i]) {
                                    break main_switch;
                                }
                            }
                            // yes, does match...
                            _inputPtr = ptr + len;
                            final String name = str.getValue();
                            if (_seenNames != null) {
                               if (_seenNameCount >= _seenNames.length) {
                                   _seenNames = _expandSeenNames(_seenNames);
                               }
                               _seenNames[_seenNameCount++] = name;
                            }
                            _streamReadContext.setCurrentName(name);
                            _updateToken(JsonToken.PROPERTY_NAME);
                            _streamReadContext.valueRead(); // [dataformats-binary#674]
                            return true;
                        }
                    }
                    break;
                case 3: // short Unicode
                    // all valid, except for 0xFF
                    {
                        int len = (ch & 0x3F);
                        if (len > 0x37) {
                            if (len == 0x3B) {
                                _updateToken(JsonToken.END_OBJECT);
                                // 21-Mar-2021, tatu: We have `inObject()`, checked already
                                _inputPtr = ptr;
                                _streamReadContext = _streamReadContext.getParent();
                                return false;
                            }
                            // error, but let's not worry about that here
                            break;
                        }
                        len += 2; // values from 2 to 57...
                        if (len == byteLen) {
                            int i = 0;
                            for (; i < len; ++i) {
                                if (nameBytes[i] != _inputBuffer[ptr+i]) {
                                    break main_switch;
                                }
                            }
                            // yes, does match...
                            _inputPtr = ptr + len;
                            final String name = str.getValue();
                            if (_seenNames != null) {
                               if (_seenNameCount >= _seenNames.length) {
                                   _seenNames = _expandSeenNames(_seenNames);
                               }
                               _seenNames[_seenNameCount++] = name;
                            }
                            _streamReadContext.setCurrentName(name);
                            _updateToken(JsonToken.PROPERTY_NAME);
                            _streamReadContext.valueRead(); // [dataformats-binary#674]
                            return true;
                        }
                    }
                    break;
                }
            }
            // wouldn't fit in buffer, just fall back to default processing
        }
        // otherwise just fall back to default handling; should occur rarely
        return (nextToken() == JsonToken.PROPERTY_NAME) && str.getValue().equals(currentName());
    }

    @Override
    public int nextNameMatch(PropertyNameMatcher matcher) throws JacksonException
    {
        // Two parsing modes; can only succeed if expecting a property name, so handle that first:
        if ((_currToken == JsonToken.PROPERTY_NAME) || !_streamReadContext.inObject()) {
            nextToken();
            return PropertyNameMatcher.MATCH_ODD_TOKEN;
        }

        if (_tokenIncomplete) {
            _skipIncomplete();
        }
        // first, clear up state
        _numTypesValid = NR_UNKNOWN;
        _tokenInputTotal = _currInputProcessed + _inputPtr;
        _binaryValue = null;

        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        // is this needed?
        _typeAsInt = ch;
        // [dataformats-binary#674] Update context index for property entries
        //   (but not for END_OBJECT marker 0xFB)
        if (ch != 0xFB) {
            _streamReadContext.valueRead();
        }
        switch (ch >> 6) {
        case 0: // misc, including end marker
            switch (ch) {
            case 0x20: // empty String as name, legal if unusual
                _updateToken(JsonToken.PROPERTY_NAME);
                _streamReadContext.setCurrentName("");
                return matcher.matchName("");
            case 0x30: // long shared
            case 0x31:
            case 0x32:
            case 0x33:
                if (_inputPtr >= _inputEnd) {
                    _loadMoreGuaranteed();
                }
                {
                    int index = ((ch & 0x3) << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
                    if (index >= _seenNameCount) {
                        _reportInvalidSharedName(index);
                    }
                    final String name = _seenNames[index]; // lgtm [java/dereferenced-value-may-be-null]
                    _streamReadContext.setCurrentName(name);
                    _updateToken(JsonToken.PROPERTY_NAME);
                    return matcher.matchName(name);
                }
            case 0x34: // long ASCII/Unicode name
                _handleLongFieldName();
                _updateToken(JsonToken.PROPERTY_NAME);
                return matcher.matchName(currentName());
            }
            break;
        case 1: // short shared, can fully process
            {
                int index = (ch & 0x3F);
                if (index >= _seenNameCount) {
                    _reportInvalidSharedName(index);
                }
                String name = _seenNames[index];
                _streamReadContext.setCurrentName(name);
                _updateToken(JsonToken.PROPERTY_NAME);
                return matcher.matchName(name);
            }
        case 2: // short ASCII
            {
                int len = 1 + (ch & 0x3f);
                int match = _nextNameOptimized(matcher, len, true);
                if (match >= 0) { // gotcha! (expected case)
                    _inputPtr += len;
                    return _nextNameMatchDecoded(matcher, match, matcher.nameLookup()[match]);
                }
                // [dataformats-binary#873]: decode via same symbol table lookup as `nextToken()`
                return _nextNameMatchDecoded(matcher, match, _findOrDecodeShortAsciiName(len));
            }
        case 3: // short Unicode
            // all valid, except for 0xFF
            ch &= 0x3F;
            if (ch > 0x37) {
                if (ch == 0x3B) {
                    // 21-Mar-2021, tatu: We have `inObject()`, checked already
                    _streamReadContext = _streamReadContext.getParent();
                    _updateToken(JsonToken.END_OBJECT);
                    return PropertyNameMatcher.MATCH_END_OBJECT;
                }
                break;
            } else {
                final int len = ch + 2; // values from 2 to 57...
                int match = _nextNameOptimized(matcher, len, false);
                if (match >= 0) { // gotcha! (expected case)
                    _inputPtr += len;
                    return _nextNameMatchDecoded(matcher, match, matcher.nameLookup()[match]);
                }
                // [dataformats-binary#873]: decode via same symbol table lookup as `nextToken()`
                return _nextNameMatchDecoded(matcher, match, _findOrDecodeShortUnicodeName(len));
            }
        }
        // Other byte values are illegal
        throw _constructReadException(
"Invalid type marker byte 0x%02X for expected property name (or END_OBJECT marker)",
_typeAsInt);
    }

    /**
     * @param ascii Whether name is a "short ASCII" name, in which case all bytes
     *    are verified to be 7-bit ASCII ([dataformats-binary#885]) before matching
     */
    private final int _nextNameOptimized(PropertyNameMatcher matcher, int len,
            boolean ascii)
        throws JacksonException
    {
        if ((_inputEnd - _inputPtr) < len) {
            _loadToHaveAtLeast(len);
        }
        final byte[] inBuf = _inputBuffer;
        int inPtr = _inputPtr;

        // [dataformats-binary#887]: last quad padded (same as with symbol table
        // lookups; after ASCII check), as expected by `BinaryNameMatcher` constructed
        // by `SmileFactory`; otherwise leading NUL bytes of last quad would be lost

        // First: maybe we already have this name decoded?
        if (len < 5) {
            int q = _decodePartialQuad(inBuf, inPtr, len);
            if (ascii && (q & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, inPtr, len);
            }
            return matcher.matchByQuad(_padLastQuad(q, len));
        }

        // First quadbyte is easy
        int q1 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 9) {
            int q2 = _decodePartialQuad(inBuf, inPtr, len - 4);
            if (ascii && ((q1 | q2) & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, _inputPtr, len);
            }
            return matcher.matchByQuad(q1, _padLastQuad(q2, len - 4));
        }

        int q2 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 13) {
            int q3 = _decodePartialQuad(inBuf, inPtr, len - 8);
            if (ascii && ((q1 | q2 | q3) & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, _inputPtr, len);
            }
            return matcher.matchByQuad(q1, q2, _padLastQuad(q3, len - 8));
        }
        return _nextNameFromSymbolsLong(matcher, len, q1, q2, ascii);
    }

    /**
     * Method for locating names longer than 8 bytes (in UTF-8)
     */
    private final int _nextNameFromSymbolsLong(PropertyNameMatcher matcher,
            int len, int q1, int q2, boolean ascii)
        throws JacksonException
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
        final int fullLen = len;
        int offset = 2;
        int inPtr = _inputPtr+8;
        len -= 8;

        final byte[] inBuf = _inputBuffer;
        int or = q1 | q2;
        do {
            int q = _decodeQuad(inBuf, inPtr);
            _quadBuffer[offset++] = q;
            or |= q;
            inPtr += 4;
        } while ((len -= 4) > 3);
        // and then leftovers
        int lastQ = 0;
        if (len > 0) {
            lastQ = _decodePartialQuad(inBuf, inPtr, len);
            or |= lastQ;
        }
        // [dataformats-binary#885]: verify ASCII-ness before 0xFF checks
        if (ascii && (or & NON_ASCII_QUAD_MASK) != 0) {
            _reportInvalidShortAsciiName(inBuf, _inputPtr, fullLen);
        }
        if (len > 0) {
            _quadBuffer[offset++] = _padLastQuad(lastQ, len);
        } else {
            _verifyLastFullQuad(_quadBuffer[offset-1]);
        }
        return matcher.matchByQuad(_quadBuffer, offset);
    }

    private int _nextNameMatchDecoded(PropertyNameMatcher matcher, int match, String name)
        throws JacksonException
    {
        if (_seenNames != null) {
            if (_seenNameCount >= _seenNames.length) {
                _seenNames = _expandSeenNames(_seenNames);
            }
            _seenNames[_seenNameCount++] = name;
        }
        _streamReadContext.setCurrentName(name);
        _updateToken(JsonToken.PROPERTY_NAME);
        if (match >= 0) {
            return match;
        }
        // 07-Feb-2017, tatu: May actually have match in non-quad part (esp. for case-insensitive)
        return matcher.matchName(name);
    }

    /*
    /**********************************************************************
    /* Optimized traversal: scalars
    /**********************************************************************
     */

    @Override
    public String nextStringValue() throws JacksonException
    {
        // can't get text value if expecting name, so
        if (!_streamReadContext.inObject() || _currToken == JsonToken.PROPERTY_NAME) {
            if (_tokenIncomplete) {
                _skipIncomplete();
            }
            int ptr = _inputPtr;
            // (note: absolute offset, so fine to set before possibly loading more)
            _tokenInputTotal = _currInputProcessed + ptr;
            if (ptr >= _inputEnd) {
                if (!_loadMore()) {
                	_eofAsNextToken();
                    return null;
                }
                ptr = _inputPtr;
            }
            int ch = _inputBuffer[ptr++] & 0xFF;
            _typeAsInt = ch;

            // also: clear any data retained so far
            _binaryValue = null;

            switch (ch >> 5) {
            case 0: // short shared string value reference
                if (ch != 0) {
                    // _handleSharedString...
                    --ch;
                    if (ch >= _seenStringValueCount) {
                        _reportInvalidSharedStringValue(ch);
                    }
                    _inputPtr = ptr;
                    String text = _seenStringValues[ch];
                    _textBuffer.resetWithString(text);
                    _updateToken(JsonToken.VALUE_STRING);
                    return text;
                } else {
                    // important: this is invalid, don't accept
                    throw _constructReadException("Invalid token byte 0x00");
                }

            case 1: // simple literals, numbers
                {
                    int typeBits = ch & 0x1F;
                    if (typeBits == 0x00) {
                        _inputPtr = ptr;
                        _textBuffer.resetWithEmpty();
                        _updateToken(JsonToken.VALUE_STRING);
                        return "";
                    }
                }
                break;
            case 2: // tiny ASCII
                // fall through
            case 3: // short ASCII
                _updateToken(JsonToken.VALUE_STRING);
                _inputPtr = ptr;
                {
                    final String text = _decodeShortAsciiValue(1 + (ch & 0x3F));
                    if (_seenStringValueCount >= 0) { // shared text values enabled
                        if (_seenStringValueCount < _seenStringValues.length) {
                            _seenStringValues[_seenStringValueCount++] = text;
                        } else {
                            _expandSeenStringValues(text);
                        }
                    }
                    return text;
                }

            case 4: // tiny Unicode
                // fall through
            case 5: // short Unicode
                _updateToken(JsonToken.VALUE_STRING);
                _inputPtr = ptr;
                {
                    final String text = _decodeShortUnicodeValue(2 + (ch & 0x3F));
                    if (_seenStringValueCount >= 0) { // shared text values enabled
                        if (_seenStringValueCount < _seenStringValues.length) {
                            _seenStringValues[_seenStringValueCount++] = text;
                        } else {
                            _expandSeenStringValues(text);
                        }
                    }
                    return text;
                }
            case 6: // small integers; zigzag encoded
                break;
            case 7: // binary/long-text/long-shared/start-end-markers
                // TODO: support longer strings too?
                /*
                switch (ch & 0x1F) {
                case 0x00: // long variable length ASCII
                case 0x04: // long variable length unicode
                    _tokenIncomplete = true;
                    return _updateToken(JsonToken.VALUE_STRING);
                case 0x08: // binary, 7-bit
                    break main;
                case 0x0C: // long shared string
                case 0x0D:
                case 0x0E:
                case 0x0F:
                    if (_inputPtr >= _inputEnd) {
                        _loadMoreGuaranteed();
                    }
                    return _handleSharedString(((ch & 0x3) << 8) + (_inputBuffer[_inputPtr++] & 0xFF));
                }
                break;
                */
                break;
            }
        }
        // otherwise fall back to generic handling (note: we do NOT assign 'ptr')
        return (nextToken() == JsonToken.VALUE_STRING) ? getString() : null;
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
        if (_tokenIncomplete) {
            // Binary values have no textual representation: avoid decoding them
            if (_currToken == JsonToken.VALUE_EMBEDDED_OBJECT) {
                return null;
            }
            _tokenIncomplete = false;
            // Let's inline part of "_finishToken", common case
            int tb = _typeAsInt;
            int type = (tb >> 5);
            if (type == 2 || type == 3) { // tiny & short ASCII
                return _decodeShortAsciiValue(1 + (tb & 0x3F));
            }
            if (type == 4 || type == 5) { // tiny & short Unicode
                 // short unicode; note, lengths 2 - 65  (off-by-one compared to ASCII)
                return _decodeShortUnicodeValue(2 + (tb & 0x3F));
            }
            _finishToken();
        }
        if (_currToken == JsonToken.VALUE_STRING) {
            return _textBuffer.contentsAsString();
        }
        JsonToken t = _currToken;
        if (t == null) { // null only before/after document
            return null;
        }
        if (t == JsonToken.PROPERTY_NAME) {
            return _streamReadContext.currentName();
        }
        if (t.isNumeric()) { // TODO: optimize?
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
                return _textBuffer.getTextBuffer();
            }
            if (_currToken == JsonToken.PROPERTY_NAME) {
                return _streamReadContext.currentName().toCharArray();
            }
            if (_currToken.isNumeric()) { // TODO: optimize?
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
                return _textBuffer.size();
            }
            if (_currToken == JsonToken.PROPERTY_NAME) {
                return _streamReadContext.currentName().length();
            }
            if ((_currToken == JsonToken.VALUE_NUMBER_INT)
                    || (_currToken == JsonToken.VALUE_NUMBER_FLOAT)) {
                // TODO: optimize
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
        // inlined 'getString()' for common case of having String
        if (_tokenIncomplete) {
            _tokenIncomplete = false;
            int tb = _typeAsInt;
            int type = (tb >> 5);
            if (type == 2 || type == 3) { // tiny & short ASCII
                return _decodeShortAsciiValue(1 + (tb & 0x3F));
            }
            if (type == 4 || type == 5) { // tiny & short Unicode
                return _decodeShortUnicodeValue(2 + (tb & 0x3F));
            }
            _finishToken();
        }
        if (_currToken == JsonToken.VALUE_STRING) {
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

    @Override
    protected void _finishStringValue() throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
    }

    /*
    /**********************************************************************
    /* Public API, access to token information, binary
    /**********************************************************************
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
        // Ok, first, unlikely (but legal?) case where someone already requested binary data:
        if (!_tokenIncomplete) {
            if (_binaryValue == null) { // most likely already read...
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

        // otherwise, handle, mark as complete
        // first, raw inlined binary data (simple)
        if (_typeAsInt == SmileConstants.INT_MISC_BINARY_RAW) {
            final int totalCount = _readUnsignedVInt();
            int left = totalCount;
            while (left > 0) {
                int avail = _inputEnd - _inputPtr;
                if (_inputPtr >= _inputEnd) {
                    _loadMoreGuaranteed();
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
            return totalCount;
        }
        if (_typeAsInt != SmileConstants.INT_MISC_BINARY_7BIT) {
            _throwInternal();
        }
        // or, alternative, 7-bit encoded stuff:
        final int totalCount = _readUnsignedVInt();
        byte[] encodingBuffer = _ioContext.allocBase64Buffer();
        try {
            _readBinaryEncoded(out, totalCount, encodingBuffer);
        } finally {
            _ioContext.releaseBase64Buffer(encodingBuffer);
        }
        _tokenIncomplete = false;
        return totalCount;
    }

    private void _readBinaryEncoded(OutputStream out, int length, byte[] buffer) throws JacksonException
    {
        int outPtr = 0;
        final int lastSafeOut = buffer.length - 7;
        // first handle all full 7/8 units
        while (length > 7) {
            if ((_inputEnd - _inputPtr) < 8) {
                _loadToHaveAtLeast(8);
            }
            if (Smile7BitBinaryCodec.decodeChunk(_inputBuffer, _inputPtr, buffer, outPtr)) {
                _inputPtr += 8;
                outPtr += 7;
            } else {
                int i1 = (_inputBuffer[_inputPtr++] << 25)
                    + (_inputBuffer[_inputPtr++] << 18)
                    + (_inputBuffer[_inputPtr++] << 11)
                    + (_inputBuffer[_inputPtr++] << 4);
                int x = _inputBuffer[_inputPtr++];
                i1 += x >> 3;
                int i2 = ((x & 0x7) << 21)
                    + (_inputBuffer[_inputPtr++] << 14)
                    + (_inputBuffer[_inputPtr++] << 7)
                    + _inputBuffer[_inputPtr++];
                // Ok: got our 7 bytes, just need to split, copy
                buffer[outPtr++] = (byte)(i1 >> 24);
                buffer[outPtr++] = (byte)(i1 >> 16);
                buffer[outPtr++] = (byte)(i1 >> 8);
                buffer[outPtr++] = (byte)i1;
                buffer[outPtr++] = (byte)(i2 >> 16);
                buffer[outPtr++] = (byte)(i2 >> 8);
                buffer[outPtr++] = (byte)i2;
            }
            length -= 7;
            // ensure there's always room for at least 7 bytes more after looping:
            if (outPtr > lastSafeOut) {
                try {
                    out.write(buffer, 0, outPtr);
                } catch (IOException e) {
                    throw _wrapIOFailure(e);
                }
                outPtr = 0;
            }
        }
        // and then leftovers: n+1 bytes to decode n bytes
        if (length > 0) {
            if ((_inputEnd - _inputPtr) < (length+1)) {
                _loadToHaveAtLeast(length+1);
            }
            int value = _inputBuffer[_inputPtr++];
            for (int i = 1; i < length; ++i) {
                value = (value << 7) + _inputBuffer[_inputPtr++];
                buffer[outPtr++] = (byte) (value >> (7 - i));
            }
            // last byte is different, has remaining 1 - 6 bits, right-aligned
            value <<= length;
            buffer[outPtr++] = (byte) (value + _inputBuffer[_inputPtr++]);
        }
        if (outPtr > 0) {
            try {
                out.write(buffer, 0, outPtr);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
        }
    }

    // @since 2.13
    private final byte[] _getBinaryFromString(Base64Variant variant) throws JacksonException
    {
        if (_tokenIncomplete) {
            _finishToken();
        }
        if (_binaryValue == null) {
            // 26-Jun-2021, tatu: Copied from ParserBase (except no recycling of BAB here)
            ByteArrayBuilder builder = new ByteArrayBuilder();
            _decodeBase64(getString(), builder, variant);
            _binaryValue = builder.toByteArray();
        }
        return _binaryValue;
    }

    /*
    /**********************************************************************
    /* Internal methods, property name parsing
    /**********************************************************************
     */

    /**
     * Method that handles initial token type recognition for token
     * that has to be either PROPERTY_NAME or END_OBJECT.
     */
    protected final JsonToken _handlePropertyName() throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int ch = _inputBuffer[_inputPtr++] & 0xFF;
        // is this needed?
        _typeAsInt = ch;
        switch (ch >> 6) {
        case 0: // misc, including end marker
            switch (ch) {
            case 0x20: // empty String as name, legal if unusual
                _streamReadContext.setCurrentName("");
                return JsonToken.PROPERTY_NAME;
            case 0x30: // long shared
            case 0x31:
            case 0x32:
            case 0x33:
                if (_inputPtr >= _inputEnd) {
                    _loadMoreGuaranteed();
                }
                {
                    int index = ((ch & 0x3) << 8) + (_inputBuffer[_inputPtr++] & 0xFF);
                    if (index >= _seenNameCount) {
                        _reportInvalidSharedName(index);
                    }
                    _streamReadContext.setCurrentName(_seenNames[index]); // lgtm [java/dereferenced-value-may-be-null]
                }
                return JsonToken.PROPERTY_NAME;
            case 0x34: // long ASCII/Unicode name
                _handleLongFieldName();
                return JsonToken.PROPERTY_NAME;
            }
            break;
        case 1: // short shared, can fully process
            {
                int index = (ch & 0x3F);
                if (index >= _seenNameCount) {
                    _reportInvalidSharedName(index);
                }
                _streamReadContext.setCurrentName(_seenNames[index]); // lgtm [java/dereferenced-value-may-be-null]
            }
            return JsonToken.PROPERTY_NAME;
        case 2: // short ASCII
            {
                final int len = 1 + (ch & 0x3f);
                final String name = _findOrDecodeShortAsciiName(len);
                if (_seenNames != null) {
                    if (_seenNameCount >= _seenNames.length) {
                        _seenNames = _expandSeenNames(_seenNames);
                    }
                    _seenNames[_seenNameCount++] = name;
                }
                _streamReadContext.setCurrentName(name);
            }
            return JsonToken.PROPERTY_NAME;
        case 3: // short Unicode
            // all valid, except for 0xFF
            ch &= 0x3F;
            {
                if (ch > 0x37) {
                    if (ch == 0x3B) {
                        // Must be in Object context, no need to check
                        _streamReadContext = _streamReadContext.getParent();
                        return JsonToken.END_OBJECT;
                    }
                } else {
                    final int len = ch + 2; // values from 2 to 57...
                    final String name = _findOrDecodeShortUnicodeName(len);
                    if (_seenNames != null) {
                        if (_seenNameCount >= _seenNames.length) {
                            _seenNames = _expandSeenNames(_seenNames);
                        }
                        _seenNames[_seenNameCount++] = name;
                    }
                    _streamReadContext.setCurrentName(name);
                    return JsonToken.PROPERTY_NAME;
                }
            }
            break;
        }
        // Other byte values are illegal
        throw _constructReadException(
"Invalid type marker byte 0x%02X for expected property name (or END_OBJECT marker)",
_typeAsInt);
    }

    // NOTE: [dataformats-binary#726] `maxNameLength` NOT enforced for these
    //   shortest names: enforcement is approximate, effective minimum limit
    //   being 64 bytes here (57 for short Unicode names, and the length of the
    //   name caller asked for, for the fast path of
    //   `nextName(SerializableString)`). Length is capped by the 6-bit
    //   length field of the type byte, so it is not attacker-controlled beyond
    //   that; longer names use the "long name" encoding, decoded by
    //   `_handleLongFieldName()`, which does enforce the limit
    private String _findOrDecodeShortAsciiName(final int len) throws JacksonException
    {
        // First things first: must ensure all in buffer
        if ((_inputEnd - _inputPtr) < len) {
            _loadToHaveAtLeast(len);
        }
        if (_symbolsCanonical) {
            // [dataformats-binary#885]: ASCII-ness verified during lookup
            String name = _findDecodedFromSymbols(len, true);
            if (name != null) {
                _inputPtr += len;
            } else {
                name = _decodeShortAsciiName(len);
                name = _addDecodedToSymbols(len, name);
            }
            return name;
        }
        // if not canonicalizing, much simpler -- but still need to verify
        // [dataformats-binary#885]: all bytes are ASCII. US-ASCII decoding maps
        // non-ASCII bytes to U+FFFD, which cannot otherwise occur; and check is
        // cheap for valid (Latin-1 coded) Strings
        final String name = _decodeShortAsciiName(len);
        if (name.indexOf(0xFFFD) >= 0) {
            _inputPtr -= len; // for error location to point to start of name
            _reportInvalidShortAsciiName(_inputBuffer, _inputPtr, len);
        }
        return name;
    }

    // NOTE: [dataformats-binary#726] see `_findOrDecodeShortAsciiName()` for
    //   why `maxNameLength` is not enforced for short names
    private String _findOrDecodeShortUnicodeName(final int len) throws JacksonException
    {
        // First things first: must ensure all in buffer
        if ((_inputEnd - _inputPtr) < len) {
            _loadToHaveAtLeast(len);
        }
        if (_symbolsCanonical) {
            String name = _findDecodedFromSymbols(len, false);
            if (name != null) {
                _inputPtr += len;
            } else {
                name = _decodeShortUnicodeName(len);
                name = _addDecodedToSymbols(len, name);
            }
            return name;
        }
        // if not canonicalizing, much simpler:
        return _decodeShortUnicodeName(len);
    }

    /**
     * Method called to try to expand shared name area to fit one more potentially
     * shared String. If area is already at its biggest size, will just clear
     * the area (by setting next-offset to 0)
     */
    private final String[] _expandSeenNames(String[] oldShared)
    {
        int len = oldShared.length;
        String[] newShared;
        if (len == 0) {
            newShared = new String[DEFAULT_NAME_BUFFER_LENGTH];
        } else if (len == SmileConstants.MAX_SHARED_NAMES) { // too many? Just flush...
      	   newShared = oldShared;
      	   _seenNameCount = 0; // could also clear, but let's not yet bother
        } else {
            int newSize = (len == DEFAULT_NAME_BUFFER_LENGTH) ? 256 : SmileConstants.MAX_SHARED_NAMES;
            newShared = Arrays.copyOf(oldShared, newSize);
        }
        return newShared;
    }

    private final String _addDecodedToSymbols(int len, String name)
    {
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

    private final String _decodeShortAsciiName(int len) throws JacksonException
    {
        // note: caller ensures we have enough bytes available
        // also note that since it's a short name (64 bytes), segment WILL have enough space
        // Java 17+ has optimized String constructor for ASCII byte arrays
        final int inPtr = _inputPtr;
        _inputPtr = inPtr + len;
        String str = new String(_inputBuffer, inPtr, len, StandardCharsets.US_ASCII);
        _textBuffer.resetWithString(str);
        return str;
    }

    /**
     * Helper method used to decode short Unicode string, length for which actual
     * length (in bytes) is known
     *
     * @param len Length between 1 and 64
     */
    private final String _decodeShortUnicodeName(int len)
        throws JacksonException
    {
        // note: caller ensures we have enough bytes available
        int outPtr = 0;
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        int inPtr = _inputPtr;
        // [dataformats-binary#861]: advance past the whole name first, so that
        //   parser is not left pointing within name on error
        _inputPtr += len;
        final int[] codes = SmileConstants.sUtf8UnitLengths;
        final byte[] inBuf = _inputBuffer;
        for (final int end = inPtr + len; inPtr < end; ) {
            int i = inBuf[inPtr++] & 0xFF;
            int code = codes[i];
            if (code != 0) {
                // 08-Jul-2021, tatu: As per [dataformats-binary#] need to
                //     be careful wrt end-of-buffer truncated codepoints
                if ((inPtr + code) > end) {
                    final int firstCharOffset = len - (end - inPtr) - 1;
                    _reportTruncatedUTF8InName(len, firstCharOffset, i, code);
                }
                // trickiest one, need surrogate handling
                // [dataformats-binary#861]: validate continuation bytes, code point
                switch (code) {
                case 1:
                    i = _decodeUTF8InBuffer2(inBuf, inPtr, i, true, true);
                    ++inPtr;
                    break;
                case 2:
                    i = _decodeUTF8InBuffer3(inBuf, inPtr, i, true, true);
                    inPtr += 2;
                    break;
                case 3:
                    i = _decodeUTF8InBuffer4(inBuf, inPtr, i, true, true);
                    inPtr += 3;
                    // note: this is the codepoint value; need to split, too
                    i -= 0x10000;
                    outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                    i = 0xDC00 | (i & 0x3FF);
                    break;
                default: // invalid
                    // NOTE: _inputPtr already points past the name; report the
                    //   invalid byte's location without moving it back
                    throw _constructReadExceptionAt(inPtr, String.format(
"Invalid byte 0x%02X in short Unicode text block", i));
                }
            }
            outBuf[outPtr++] = (char) i;
        }
        return _textBuffer.setCurrentAndReturn(outPtr);
    }

    // note: slightly edited copy of UTF8StreamParser.addName()
    private final String _decodeLongUnicodeName(int[] quads, int byteLen, int quadLen,
            boolean addToSymbolTable)
        throws JacksonException
    {
        int lastQuadBytes = byteLen & 3;
        // Ok: must decode UTF-8 chars. No other validation SHOULD be needed (except bounds checks?)

        // Note: last quad is not correctly aligned (leading zero bytes instead
        // need to shift a bit, instead of trailing). Only need to shift it
        // for UTF-8 decoding; need revert for storage (since key will not
        // be aligned, to optimize lookup speed)
        //
        int lastQuad;
        if (lastQuadBytes > 0) {
            lastQuad = quads[quadLen-1];
            // 8/16/24 bit left shift
            quads[quadLen-1] = (lastQuad << ((4 - lastQuadBytes) << 3));
        } else {
            lastQuad = 0;
        }

        char[] cbuf = _textBuffer.emptyAndGetCurrentSegment();
        int cix = 0;

        for (int ix = 0; ix < byteLen; ) {
            int ch = quads[ix >> 2]; // current quad, need to shift+mask
            int byteIx = (ix & 3);
            ch = (ch >> ((3 - byteIx) << 3)) & 0xFF;
            ++ix;

            if (ch > 127) { // multi-byte
                // [dataformats-binary#861]: use shared table so that lead bytes
                //   for overlong 2-byte forms, beyond U+10FFFF, are rejected
                int needed = SmileConstants.sUtf8UnitLengths[ch];
                if (needed < 0) { // 5- and 6-byte chars not valid chars
                    _reportInvalidInitial(ch);
                }
                final int lead = ch;
                // Mask lead byte: 0x1F for 2-byte, 0x0F for 3-byte, 0x07 for 4-byte
                ch &= (0x3F >> needed);
                if ((ix + needed) > byteLen) {
                    _reportInvalidEOF(" in long property name", JsonToken.PROPERTY_NAME);
                }

                // Ok, always need at least one more:
                int ch2 = quads[ix >> 2]; // current quad, need to shift+mask
                byteIx = (ix & 3);
                ch2 = (ch2 >> ((3 - byteIx) << 3));
                ++ix;

                if ((ch2 & 0xC0) != 0x080) {
                    _reportInvalidOtherInName(ch2 & 0xFF);
                }
                // second byte, as raw signed byte, for range check below
                final int second = (byte) ch2;
                ch = (ch << 6) | (ch2 & 0x3F);
                if (needed > 1) {
                    ch2 = quads[ix >> 2];
                    byteIx = (ix & 3);
                    ch2 = (ch2 >> ((3 - byteIx) << 3));
                    ++ix;

                    if ((ch2 & 0xC0) != 0x080) {
                        _reportInvalidOtherInName(ch2 & 0xFF);
                    }
                    ch = (ch << 6) | (ch2 & 0x3F);
                    if (needed > 2) { // 4 bytes? (need surrogates on output)
                        ch2 = quads[ix >> 2];
                        byteIx = (ix & 3);
                        ch2 = (ch2 >> ((3 - byteIx) << 3));
                        ++ix;
                        if ((ch2 & 0xC0) != 0x080) {
                            _reportInvalidOtherInName(ch2 & 0xFF);
                        }
                        ch = (ch << 6) | (ch2 & 0x3F);
                    }
                }
                // [dataformats-binary#861]: validate decoded code point
                if (needed > 1) {
                    if (needed > 2) {
                        _verifyUTF8_4(lead, second, ch, true);
                    } else {
                        _verifyUTF8_3(lead, second, ch, true);
                    }
                }
                if (needed > 2) { // surrogate pair? once again, let's output one here, one later on
                    ch -= 0x10000; // to normalize it starting with 0x0
                    if (cix >= cbuf.length) {
                        cbuf = _textBuffer.expandCurrentSegment();
                    }
                    cbuf[cix++] = (char) (0xD800 + (ch >> 10));
                    ch = 0xDC00 | (ch & 0x03FF);
                }
            }
            if (cix >= cbuf.length) {
                cbuf = _textBuffer.expandCurrentSegment();
            }
            cbuf[cix++] = (char) ch;
        }

        // Ok. Now we have the character array, and can construct the String
        String baseName = new String(cbuf, 0, cix);
        // And finally, un-align if necessary
        if (lastQuadBytes > 0) {
            quads[quadLen-1] = lastQuad;
        }
        if (addToSymbolTable) {
            return _symbols.addName(baseName, quads, quadLen);
        }
        return baseName;
    }

    private final String _handleLongFieldName() throws JacksonException
    {
        // First: gather quads we need, looking for end marker
        final byte[] inBuf = _inputBuffer;
        int quads = 0;
        int bytes = 0;
        int q = 0;

        while (true) {
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            byte b = inBuf[_inputPtr++];
            if (BYTE_MARKER_END_OF_STRING == b) {
                bytes = 0;
                break;
            }
            q = ((int) b) & 0xFF;
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            b = inBuf[_inputPtr++];
            if (BYTE_MARKER_END_OF_STRING == b) {
                bytes = 1;
                break;
            }
            q = (q << 8) | (b & 0xFF);
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            b = inBuf[_inputPtr++];
            if (BYTE_MARKER_END_OF_STRING == b) {
                bytes = 2;
                break;
            }
            q = (q << 8) | (b & 0xFF);
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            b = inBuf[_inputPtr++];
            if (BYTE_MARKER_END_OF_STRING == b) {
                bytes = 3;
                break;
            }
            q = (q << 8) | (b & 0xFF);
            if (quads >= _quadBuffer.length) {
                _quadBuffer = _growNameDecodeBuffer(_quadBuffer, 256); // grow by 1k
            }
            _quadBuffer[quads++] = q;
        }
        final int byteLen = (quads << 2) + bytes;
        // [dataformats-binary#726]: verify name length before looking it up or
        //   decoding it: must be checked before symbol table lookup since a hit
        //   would otherwise bypass validation for all but the first occurrence
        //   (and before content checks, so over-long names report length violation)
        _streamReadConstraints.validateNameLength(byteLen);
        // and if we have more bytes, append those too
        if (bytes > 0) {
            if (quads >= _quadBuffer.length) {
                _quadBuffer = _growNameDecodeBuffer(_quadBuffer, 256);
            }
            q = _padLastQuad(q, bytes);
            _quadBuffer[quads++] = q;
        } else if (quads > 0) {
            _verifyLastFullQuad(_quadBuffer[quads-1]);
        }
        // Know this name already?
        String name = _symbolsCanonical ?
            _symbols.findName(_quadBuffer, quads) : null;
        if (name == null) {
            name = _decodeLongUnicodeName(_quadBuffer, byteLen, quads,
                    _symbolsCanonical);
        }
        if (_seenNames != null) {
           if (_seenNameCount >= _seenNames.length) {
               _seenNames = _expandSeenNames(_seenNames);
           }
           _seenNames[_seenNameCount++] = name;
        }
        _streamReadContext.setCurrentName(name);
        return name;
    }

    /**
     * Helper method for trying to find specified encoded UTF-8 byte sequence
     * from symbol table; if successful avoids actual decoding to String.
     *<p>
     * NOTE: caller MUST ensure input buffer has enough content.
     *
     * @param ascii Whether name is a "short ASCII" name, in which case all bytes
     *    are verified to be 7-bit ASCII ([dataformats-binary#885]) before lookup
     *    (and before padding of the last quad, which would otherwise report 0xFF
     *    with a different error message)
     */
    private final String _findDecodedFromSymbols(final int len, final boolean ascii)
        throws JacksonException
    {
        final byte[] inBuf = _inputBuffer;
        int inPtr = _inputPtr;

        // First: maybe we already have this name decoded?
        if (len < 5) {
            int q = _decodePartialQuad(inBuf, inPtr, len);
            if (ascii && (q & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, inPtr, len);
            }
            q = _padLastQuad(q, len);
            _quad1 = q;
            return _symbols.findName(q);
        }

        // First quadbyte is easy
        int q1 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 9) {
            int q2 = _decodePartialQuad(inBuf, inPtr, len - 4);
            if (ascii && ((q1 | q2) & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, _inputPtr, len);
            }
            q2 = _padLastQuad(q2, len - 4);
            _quad1 = q1;
            _quad2 = q2;
            return _symbols.findName(q1, q2);
        }

        int q2 = _decodeQuad(inBuf, inPtr);
        inPtr += 4;

        if (len < 13) {
            int q3 = _decodePartialQuad(inBuf, inPtr, len - 8);
            if (ascii && ((q1 | q2 | q3) & NON_ASCII_QUAD_MASK) != 0) {
                _reportInvalidShortAsciiName(inBuf, _inputPtr, len);
            }
            q3 = _padLastQuad(q3, len - 8);
            _quad1 = q1;
            _quad2 = q2;
            _quad3 = q3;
            return _symbols.findName(q1, q2, q3);
        }
        return _findDecodedFixed12(len, q1, q2, ascii);
    }

    /**
     * Method for locating names longer than 12 bytes (in UTF-8)
     */
    private final String _findDecodedFixed12(int len, int q1, int q2, boolean ascii)
        throws JacksonException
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
        final int fullLen = len;
        int offset = 2;
        int inPtr = _inputPtr+8;
        len -= 8;

        final byte[] inBuf = _inputBuffer;
        int or = q1 | q2;
        do {
            int q = _decodeQuad(inBuf, inPtr);
            _quadBuffer[offset++] = q;
            or |= q;
            inPtr += 4;
        } while ((len -= 4) > 3);
        // and then leftovers
        int lastQ = 0;
        if (len > 0) {
            lastQ = _decodePartialQuad(inBuf, inPtr, len);
            or |= lastQ;
        }
        // [dataformats-binary#885]: verify ASCII-ness before 0xFF checks
        if (ascii && (or & NON_ASCII_QUAD_MASK) != 0) {
            _reportInvalidShortAsciiName(inBuf, _inputPtr, fullLen);
        }
        if (len > 0) {
            _quadBuffer[offset++] = _padLastQuad(lastQ, len);
        } else {
            _verifyLastFullQuad(_quadBuffer[offset-1]);
        }
        return _symbols.findName(_quadBuffer, offset);
    }

    private static int[] _growArrayTo(int[] arr, int minSize) {
        final int size = minSize+4;
        if (arr == null) {
            return new int[size];
        }
        return Arrays.copyOf(arr, size);
    }

    /**
     * Helper method for expanding "quad" buffer used for decoding long Object
     * property names: also verifies that name length does not exceed maximum
     * allowed, so that an unbounded name cannot be buffered in full before
     * being checked ([dataformats-binary#726]).
     *<p>
     * Enforcement here is incremental and hence approximate: check is made
     * against the capacity of the buffer being grown, so a name may exceed
     * {@code maxNameLength} by up to the growth increment before it is caught.
     * The exact length is verified once the whole name has been read.
     *
     * @since 2.18.10
     */
    private int[] _growNameDecodeBuffer(int[] arr, int more) throws JacksonException {
        // the following check will fail if the array is already bigger than is allowed for names
        _streamReadConstraints.validateNameLength(arr.length << 2);
        return _growArrayTo(arr, arr.length + more);
    }

    // Helper method for [dataformats-binary#312] (masking of 0x00 character),
    // `_padLastQuad()`, lives in `SmileParserBase`, shared with non-blocking
    // parser ([dataformats-binary#761])

    /*
    /**********************************************************************
    /* Internal methods, secondary parsing
    /**********************************************************************
     */

    @Override
    protected void _parseNumericValue() throws JacksonException
    {
        if (_tokenIncomplete) {
            _tokenIncomplete = false;
            int tb = _typeAsInt;
    	        // ensure we got a numeric type with value that is lazily parsed
            if ((tb >> 5) == 1) {
                _finishNumberToken(tb);
                return;
            }
        }
        throw _constructReadException("Current token (%s) not numeric, cannot use numeric value accessors", _currToken);
    }

    @Override
    protected boolean _parseNumericValueIfNumber() throws JacksonException
    {
        if (_tokenIncomplete) {
            _tokenIncomplete = false;
            int tb = _typeAsInt;
             // ensure we got a numeric type with value that is lazily parsed
            if ((tb >> 5) == 1) {
                _finishNumberToken(tb);
                return true;
            }
        }
        return false;
    }

    /*
    @Override // since 2.6
    protected int _parseIntValue() throws JacksonException
    {
        // Inlined variant of: _parseNumericValue(NR_INT)
        if (_tokenIncomplete) {
            _tokenIncomplete = false;
            if ((_typeAsInt & 0x1F) == 4) {
                _finishInt(); // vint
                return _numberInt;
            }
            _finishNumberToken(_typeAsInt);
        }
        if ((_numTypesValid & NR_INT) == 0) {
            convertNumberToInt();
        }
        return _numberInt;
    }
    */

    /**
     * Method called to finish parsing of a token so that token contents
     * are retrievable
     */
    protected final void _finishToken() throws JacksonException
    {
        _tokenIncomplete = false;
        int tb = _typeAsInt;

        int type = (tb >> 5);
        if (type == 1) { // simple literals, numbers
            _finishNumberToken(tb);
            return;
        }
        if (type <= 3) { // tiny & short ASCII
            _decodeShortAsciiValue(1 + (tb & 0x3F));
            return;
        }
        if (type <= 5) { // tiny & short Unicode
             // short unicode; note, lengths 2 - 65  (off-by-one compared to ASCII)
            _decodeShortUnicodeValue(2 + (tb & 0x3F));
            return;
        }
        if (type == 7) {
            tb &= 0x1F;
            // next 3 bytes define subtype
            switch (tb >> 2) {
            case 0: // long variable length ASCII
                _decodeLongAsciiValue();
                return;
            case 1: // long variable length Unicode
                _decodeLongUnicodeValue();
                return;
            case 2: // binary, 7-bit
                _binaryValue = _read7BitBinaryWithLength();
                return;
            case 7: // binary, raw
                _binaryValue = _finishBinaryRaw();
                return;
            }
        }
        // sanity check
        _throwInternal();
    }

    protected final void _finishNumberToken(int tb) throws JacksonException
    {
        // If declared length failed validation earlier, fail again: content
        // not read, token remains incomplete (to be skipped by nextToken())
        if (_numberLengthFailure != null) {
            _tokenIncomplete = true;
            throw _numberLengthFailureAgain();
        }
        switch (tb & 0x1F) {
        case 4:
            _finishInt(); // vint
            return;
        case 5: // vlong
            _finishLong();
            return;
        case 6:
            _finishBigInteger();
            return;
        case 8: // float
            _finishFloat();
            return;
        case 9: // double
            _finishDouble();
            return;
        case 10: // big-decimal
            _finishBigDecimal();
            return;
        }
        _throwInternal();
    }

    /*
    /**********************************************************************
    /* Internal methods, secondary Number parsing
    /**********************************************************************
     */

    private final void _finishInt() throws JacksonException
    {
        _numTypesValid = NR_INT;
        _numberType = NumberType.INT;
        int ptr = _inputPtr;
        if ((ptr + 5) >= _inputEnd) {
            _finishIntSlow();
            return;
        }
        int value = _inputBuffer[ptr++];
        int i;
        if (value < 0) { // 6 bits
            value &= 0x3F;
        } else {
            i = _inputBuffer[ptr++];
            if (i >= 0) { // 13 bits
                value = (value << 7) + i;
                i = _inputBuffer[ptr++];
                if (i >= 0) {
                    value = (value << 7) + i;
                    i = _inputBuffer[ptr++];
                    if (i >= 0) {
                        value = (value << 7) + i;
                        // and then we must get negative
                        i = _inputBuffer[ptr++];
                        if (i >= 0) {
                            throw _constructReadException("Corrupt input; 32-bit VInt extends beyond 5 data bytes");
                        }
                    }
                }
            }
            value = (value << 6) + (i & 0x3F);
        }
        _inputPtr = ptr;
        _numberInt = SmileUtil.zigzagDecode(value);
    }

    private final void _finishIntSlow() throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int value = _inputBuffer[_inputPtr++];
        int i;
    	    if (value < 0) { // 6 bits
    	        value &= 0x3F;
    	    } else {
    	        if (_inputPtr >= _inputEnd) {
    	            _loadMoreGuaranteed();
    	        }
    	        i = _inputBuffer[_inputPtr++];
    	        if (i >= 0) { // 13 bits
    	            value = (value << 7) + i;
    	            if (_inputPtr >= _inputEnd) {
    	                _loadMoreGuaranteed();
    	            }
    	            i = _inputBuffer[_inputPtr++];
    	            if (i >= 0) {
    	                value = (value << 7) + i;
    	                if (_inputPtr >= _inputEnd) {
    	                    _loadMoreGuaranteed();
    	                }
    	                i = _inputBuffer[_inputPtr++];
    	                if (i >= 0) {
    	                    value = (value << 7) + i;
    	                    // and then we must get negative
    	                    if (_inputPtr >= _inputEnd) {
    	                        _loadMoreGuaranteed();
    	                    }
    	                    i = _inputBuffer[_inputPtr++];
    	                    if (i >= 0) {
    	                        throw _constructReadException("Corrupt input; 32-bit VInt extends beyond 5 data bytes");
    	                    }
    	                }
    	            }
    	        }
    	        value = (value << 6) + (i & 0x3F);
    	    }
        _numberInt = SmileUtil.zigzagDecode(value);
    }

    private final void  _finishLong() throws JacksonException
    {
        _numTypesValid = NR_LONG;
        _numberType = NumberType.LONG;
        int ptr = _inputPtr;
        final int maxEnd = ptr+11;
        if (maxEnd >= _inputEnd) {
            _finishLongSlow();
            return;
        }
        int i = _inputBuffer[ptr++]; // first 7 bits
        i = (i << 7) + _inputBuffer[ptr++]; // 14 bits
        i = (i << 7) + _inputBuffer[ptr++]; // 21
        i = (i << 7) + _inputBuffer[ptr++];

        // Ok: couple of bytes more
        long l = i;
        do {
            int value = _inputBuffer[ptr++];
            if (value < 0) {
                l = (l << 6) + (value & 0x3F);
                _inputPtr = ptr;
                _numberLong = SmileUtil.zigzagDecode(l);
                return;
            }
            l = (l << 7) + value;
        } while (ptr < maxEnd);
        throw _constructReadException("Corrupt input; 64-bit VInt extends beyond 11 data bytes");
    }

    private final void  _finishLongSlow() throws JacksonException
    {
        // Ok, first, will always get 4 full data bytes first; 1 was already passed
        long l = (long) _fourBytesToInt();
        // and loop for the rest
        while (true) {
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            int value = _inputBuffer[_inputPtr++];
            if (value < 0) {
                l = (l << 6) + (value & 0x3F);
                _numberLong = SmileUtil.zigzagDecode(l);
                return;
    	        }
    	        l = (l << 7) + value;
    	    }
    }

    private final int _fourBytesToInt()  throws JacksonException
    {
        int ptr = _inputPtr;
        if ((ptr + 3) >= _inputEnd) {
            return _fourBytesToIntSlow();
        }
        int i = _inputBuffer[ptr++]; // first 7 bits
        i = (i << 7) + _inputBuffer[ptr++]; // 14 bits
        i = (i << 7) + _inputBuffer[ptr++]; // 21
        i = (i << 7) + _inputBuffer[ptr++];
        _inputPtr = ptr;
        return i;
    }

    private final int _fourBytesToIntSlow()  throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int i = _inputBuffer[_inputPtr++]; // first 7 bits
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        i = (i << 7) + _inputBuffer[_inputPtr++]; // 14 bits
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        i = (i << 7) + _inputBuffer[_inputPtr++]; // 21
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        return (i << 7) + _inputBuffer[_inputPtr++];
    }

    private final void _finishBigInteger() throws JacksonException
    {
        // Validate declared length before reading (and buffering) content
        final int byteLen = _readUnsignedVInt();
        try {
            _streamReadConstraints.validateIntegerLength(byteLen);
        } catch (StreamConstraintsException e) {
            throw _recordNumberLengthFailure(byteLen, e);
        }
        final byte[] raw = _read7BitBinary(byteLen);
        // [dataformats-binary#257]: 0-length special case to handle
        if (raw.length == 0) {
            _numberBigInt = BigInteger.ZERO;
        } else {
            _numberBigInt = new BigInteger(raw);
        }
        _numTypesValid = NR_BIGINT;
        _numberType = NumberType.BIG_INTEGER;
    }

    private final void _finishFloat() throws JacksonException
    {
        // just need 5 bytes to get int32 first; all are unsigned
        int i = _fourBytesToInt();
    	    if (_inputPtr >= _inputEnd) {
    	        _loadMoreGuaranteed();
    	    }
    	    i = (i << 7) + _inputBuffer[_inputPtr++];
    	    float f = Float.intBitsToFloat(i);
    	    _numberFloat = f;
         _numberType = NumberType.FLOAT;
    	    _numTypesValid = NR_FLOAT;
    }

    private final void _finishDouble() throws JacksonException
    {
        // ok; let's take two sets of 4 bytes (each is int)
        long hi = _fourBytesToInt();
        long value = (hi << 28) + (long) _fourBytesToInt();
        // and then remaining 2 bytes
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        value = (value << 7) + _inputBuffer[_inputPtr++];
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        value = (value << 7) + _inputBuffer[_inputPtr++];
        _numberDouble = Double.longBitsToDouble(value);
        _numberType = NumberType.DOUBLE;
        _numTypesValid = NR_DOUBLE;
    }

    private final void _finishBigDecimal() throws JacksonException
    {
        final int scale = SmileUtil.zigzagDecode(_readUnsignedVInt());
        // Validate declared length before reading (and buffering) content
        final int byteLen = _readUnsignedVInt();
        try {
            _streamReadConstraints.validateFPLength(byteLen);
        } catch (StreamConstraintsException e) {
            throw _recordNumberLengthFailure(byteLen, e);
        }
        final byte[] raw = _read7BitBinary(byteLen);
        // [dataformats-binary#257]: 0-length special case to handle
        if (raw.length == 0) {
            _numberBigDecimal = BigDecimal.ZERO;
        } else {
            BigInteger unscaledValue = new BigInteger(raw);
            _numberBigDecimal = new BigDecimal(unscaledValue, scale);
        }
        _numTypesValid = NR_BIGDECIMAL;
        _numberType = NumberType.BIG_DECIMAL;
    }

    protected final int _readUnsignedVInt() throws JacksonException
    {
        // 23-Mar-2021, tatu: Let's optimize a bit here: if we have 5 bytes
        //   available, can avoid further boundary checks
        if ((_inputPtr + 5) > _inputEnd) {
            return _readUnsignedVIntSlow();
        }

        int ch = _inputBuffer[_inputPtr++];
        if (ch < 0) {
            return ch & 0x3F;
        }
        int value = ch;

        // 2nd byte
        ch = _inputBuffer[_inputPtr++];
        if (ch < 0) {
            return (value << 6) + (ch & 0x3F);
        }
        value = (value << 7) + ch;

        // 3rd byte
        ch = _inputBuffer[_inputPtr++];
        if (ch < 0) {
            return (value << 6) + (ch & 0x3F);
        }
        value = (value << 7) + ch;

        // 4th byte
        ch = _inputBuffer[_inputPtr++];
        if (ch < 0) {
            return (value << 6) + (ch & 0x3F);
        }
        value = (value << 7) + ch;

        // 5th byte
        ch = _inputBuffer[_inputPtr++];
        if ((ch >= 0) // invalid, should end
                // Must validate no overflow, as well. We can have at most 31 bits
                // for unsigned int, but with 4 x 7 + 6 == 34 we could have 3 "extra" bits;
                // at this point we have accumulated 28 bits, so shifting right by 25 should
                // not leave any 1 bits left:
                || ((value >>> 25) != 0) // overflow in first byte
                ) {
            _reportInvalidUnsignedVInt(value >>> 21, ch);
        }
        return (value << 6) + (ch & 0x3F);
    }

    protected final int _readUnsignedVIntSlow() throws JacksonException
    {
        int value = 0;
        int count = 0;

        // Read first 4 bytes
        do {
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            int ch = _inputBuffer[_inputPtr++];
            if (ch < 0) { // last byte
                value = (value << 6) + (ch & 0x3F);
                return value;
            }
            value = (value << 7) + ch;
        } while (++count < 4);

        // but if we need fifth, require validation
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int ch = _inputBuffer[_inputPtr++];
        // same validation as in optimized cvase
        if ((ch >= 0) // invalid, did not end with high-bit set
                || ((value >>> 25) != 0) // overflow in first byte
                ) {
            _reportInvalidUnsignedVInt(value >>> 21, ch);
        }
        return (value << 6) + (ch & 0x3F);
    }

    protected final void _reportInvalidUnsignedVInt(int firstCh, int lastCh) throws JacksonException
    {
        if (lastCh >= 0) {
            throw _constructReadException(
"Overflow in VInt (current token %s): 5th byte (0x%02X) of 5-byte sequence must have its highest bit set to indicate end",
currentToken(), lastCh);
        }
        throw _constructReadException(
"Overflow in VInt (current token %s): 1st byte (0x%02X) of 5-byte sequence must have its top 4 bits zeroes",
currentToken(), firstCh);
    }

    /*
    /**********************************************************************
    /* Internal methods, secondary String parsing
    /**********************************************************************
     */

    protected final String _decodeShortAsciiValue(int len) throws JacksonException
    {
        if ((_inputEnd - _inputPtr) < len) {
            _loadToHaveAtLeast(len);
        }

        // Java 17+ has optimized String constructor for ASCII byte arrays
        final int inPtr = _inputPtr;
        _inputPtr = inPtr + len;
        String str = new String(_inputBuffer, inPtr, len, StandardCharsets.US_ASCII);
        _textBuffer.resetWithString(str);
        return str;
    }

    protected final String _decodeShortUnicodeValue(int byteLen) throws JacksonException
    {
        if ((_inputEnd - _inputPtr) < byteLen) {
            _loadToHaveAtLeast(byteLen);
        }
        int outPtr = 0;
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        int inPtr = _inputPtr;
        _inputPtr += byteLen;
        final int[] codes = SmileConstants.sUtf8UnitLengths;
        final byte[] inputBuf = _inputBuffer;

        for (int end = inPtr + byteLen; inPtr < end; ) {
            int i = inputBuf[inPtr++];
            if (i >= 0) {
                outBuf[outPtr++] = (char) i;
                continue;
            }
            i &= 0xFF;
            final int unitLen = codes[i];
            if ((inPtr + unitLen) > end) {
                // Last -1 to compensate for byte that was read:
                final int firstCharOffset = byteLen - (end - inPtr) - 1;
                return _reportTruncatedUTF8InString(byteLen, firstCharOffset, i, unitLen);
            }

            // [dataformats-binary#861]: validate continuation bytes, code point
            switch (unitLen) {
            case 1:
                i = _decodeUTF8InBuffer2(inputBuf, inPtr, i, true, false);
                ++inPtr;
                break;
            case 2:
                i = _decodeUTF8InBuffer3(inputBuf, inPtr, i, true, false);
                inPtr += 2;
                break;
            case 3:// trickiest one, need surrogate handling
                i = _decodeUTF8InBuffer4(inputBuf, inPtr, i, true, false);
                inPtr += 3;
                // note: this is the codepoint value; need to split, too
                i -= 0x10000;
                outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                i = 0xDC00 | (i & 0x3FF);
                break;
            default: // invalid
                // NOTE: _inputPtr already points past the String; report the
                //   invalid byte's location without moving it back
                throw _constructReadExceptionAt(inPtr,
                        String.format("Invalid byte 0x%02X in short Unicode text block", i));
            }
            outBuf[outPtr++] = (char) i;
        }
        return _textBuffer.setCurrentAndReturn(outPtr);
    }

    /**
     * Fast path shared by "long" (64+ byte) text value decoding: scans current
     * input buffer for the end-of-string marker. If found with only ASCII bytes
     * before it, the whole value is contiguous and the String can be constructed
     * straight from input bytes -- skipping the char[] round-trip (which JDK 17+
     * "Compact Strings" makes measurably cheaper).
     *<p>
     * If the marker is NOT reached (either non-ASCII content, or end of buffer),
     * the offset at which scanning stopped is returned so that the caller can
     * retain the already-verified ASCII prefix instead of scanning it again.
     *
     * @return {@code -1} if value was fully decoded into {@code _textBuffer};
     *    otherwise offset in {@code _inputBuffer} at which ASCII scan stopped
     */
    private final int _scanLongContiguousAscii() throws JacksonException
    {
        final byte[] inBuf = _inputBuffer;
        final int start = _inputPtr;
        final int end = _inputEnd;
        int ptr = start;
        while (ptr < end) {
            final byte b = inBuf[ptr];
            if (b < 0) { // end marker, or start of multi-byte UTF-8 sequence
                if (b == SmileConstants.BYTE_MARKER_END_OF_STRING) {
                    // NOTE: only advance input pointer AFTER decoding succeeds;
                    //   `resetWithASCII()` validates against `maxStringLength` and
                    //   may throw, and leaving the pointer past the offending value
                    //   would be needlessly confusing for anyone inspecting state
                    _textBuffer.resetWithASCII(inBuf, start, ptr - start);
                    _inputPtr = ptr + 1;
                    return -1;
                }
                break; // actual non-ASCII content
            }
            ++ptr;
        }
        return ptr; // marker not reached: caller decodes rest, keeping prefix
    }

    /**
     * Copies range of already-verified ASCII bytes into given output segment,
     * starting new segments as necessary; used to retain the prefix scanned by
     * {@link #_scanLongContiguousAscii()} when the fast path does not apply.
     * Advances {@code _inputPtr} past the copied range.
     *
     * @return Number of chars in the (possibly new) current segment
     */
    private final int _copyScannedAsciiPrefix(int endOffset)
    {
        final byte[] inBuf = _inputBuffer;
        int outPtr = 0;
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        for (int i = _inputPtr; i < endOffset; ++i) {
            if (outPtr >= outBuf.length) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
            }
            outBuf[outPtr++] = (char) inBuf[i];
        }
        _inputPtr = endOffset;
        return outPtr;
    }

    private final void _decodeLongAsciiValue() throws JacksonException
    {
        final int scanned = _scanLongContiguousAscii();
        if (scanned < 0) { // fully decoded from input bytes
            return;
        }
        int outPtr = _copyScannedAsciiPrefix(scanned);
        char[] outBuf = _textBuffer.getBufferWithoutReset();
        main_loop:
        while (true) {
            if (_inputPtr >= _inputEnd) {
                _loadMoreGuaranteed();
            }
            int inPtr = _inputPtr;
            int left = _inputEnd - inPtr;
            if (outPtr >= outBuf.length) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
            }
            left = Math.min(left, outBuf.length - outPtr);
            do {
                byte b = _inputBuffer[inPtr++];
                if (b == SmileConstants.BYTE_MARKER_END_OF_STRING) {
                    _inputPtr = inPtr;
                    break main_loop;
                }
                outBuf[outPtr++] = (char) b;
            } while (--left > 0);
            _inputPtr = inPtr;
        }
        _textBuffer.setCurrentLength(outPtr);
        // [dataformats-binary#824]: `TextBuffer` only validates length when
        //   finishing a segment or building a `String`/`char[]`, but not for
        //   `getTextBuffer()`, `size()` or `contentsToWriter()`, so check here
        _streamReadConstraints.validateStringLength(_textBuffer.size());
    }

    private final void _decodeLongUnicodeValue() throws JacksonException
    {
        // 21-Aug-2026, tatu: [dataformats-binary#759] Note that generator is forced to
        //   use "Unicode" token type for any text too long to speculate on, so content
        //   here may well be all-ASCII
        final int scanned = _scanLongContiguousAscii();
        if (scanned < 0) { // fully decoded from input bytes
            return;
        }
        int outPtr = _copyScannedAsciiPrefix(scanned);
        char[] outBuf = _textBuffer.getBufferWithoutReset();
        final int[] codes = SmileConstants.sUtf8UnitLengths;
        int c;
        final byte[] inputBuffer = _inputBuffer;

        main_loop:
        while (true) {
            // First the tight ASCII loop:
            ascii_loop:
            while (true) {
                int ptr = _inputPtr;
                if (ptr >= _inputEnd) {
                    _loadMoreGuaranteed();
                    ptr = _inputPtr;
                }
                if (outPtr >= outBuf.length) {
                    outBuf = _textBuffer.finishCurrentSegment();
                    outPtr = 0;
                }
                int max = _inputEnd;
                {
                    int max2 = ptr + (outBuf.length - outPtr);
                    if (max2 < max) {
                        max = max2;
                    }
                }
                while (ptr < max) {
                    c = (int) inputBuffer[ptr++] & 0xFF;
                    if (codes[c] != 0) {
                        _inputPtr = ptr;
                        break ascii_loop;
                    }
                    outBuf[outPtr++] = (char) c;
                }
                _inputPtr = ptr;
            }
            // Ok: end marker, escape or multi-byte?
            if (c == SmileConstants.INT_MARKER_END_OF_STRING) {
                break main_loop;
            }

            switch (codes[c]) {
            case 1: // 2-byte UTF
                c = _decodeUtf8_2(c);
                break;
            case 2: // 3-byte UTF
                if ((_inputEnd - _inputPtr) >= 2) {
                    c = _decodeUtf8_3fast(c);
                } else {
                    c = _decodeUtf8_3(c);
                }
                break;
            case 3: // 4-byte UTF
                c = _decodeUtf8_4(c);
                // Let's add first part right away:
                outBuf[outPtr++] = (char) (0xD800 | (c >> 10));
                if (outPtr >= outBuf.length) {
                    outBuf = _textBuffer.finishCurrentSegment();
                    outPtr = 0;
                }
                c = 0xDC00 | (c & 0x3FF);
                // And let the other char output down below
                break;
            default:
                // Is this good enough error message?
                _reportInvalidInitial(c);
            }
            // Need more room?
            if (outPtr >= outBuf.length) {
                outBuf = _textBuffer.finishCurrentSegment();
                outPtr = 0;
            }
            // Ok, let's add char to output:
            outBuf[outPtr++] = (char) c;
        }
        _textBuffer.setCurrentLength(outPtr);
        // [dataformats-binary#824]: `TextBuffer` only validates length when
        //   finishing a segment or building a `String`/`char[]`, but not for
        //   `getTextBuffer()`, `size()` or `contentsToWriter()`, so check here
        _streamReadConstraints.validateStringLength(_textBuffer.size());
    }

    /*
    /**********************************************************************
    /* Internal methods, secondary Binary data parsing
    /**********************************************************************
     */

    // Helper method for reading complete binary data value from "raw"
    // value (regular byte-per-byte)
    private final byte[] _finishBinaryRaw() throws JacksonException
    {
        int byteLen = _readUnsignedVInt();

        // 20-Mar-2021, tatu [dataformats-binary#260]: avoid eager allocation
        //   for very large content
        if (byteLen > LONGEST_NON_CHUNKED_BINARY) {
            return _finishBinaryRawLong(byteLen);
        }

        // But use simpler, no intermediate buffering, for more compact cases
        final int expLen = byteLen;
        final byte[] b = new byte[byteLen];

        int ptr = 0;
        while (byteLen > 0) {
            if (_inputPtr >= _inputEnd) {
                if (!_loadMore()) {
                    _reportIncompleteBinaryReadRaw(expLen, ptr);
                }
            }
            int toAdd = Math.min(byteLen, _inputEnd - _inputPtr);
            System.arraycopy(_inputBuffer, _inputPtr, b, ptr, toAdd);
            _inputPtr += toAdd;
            ptr += toAdd;
            byteLen -= toAdd;
        }
        return b;
    }

    protected byte[] _finishBinaryRawLong(final int expLen) throws JacksonException
    {
        int left = expLen;

        // 20-Mar-2021, tatu: Let's NOT use recycled instance since we have much
        //   longer content and there is likely less benefit of trying to recycle
        //   segments
        try (final ByteArrayBuilder bb = new ByteArrayBuilder(LONGEST_NON_CHUNKED_BINARY >> 1)) {
            while (left > 0) {
                int avail = _inputEnd - _inputPtr;
                if (avail <= 0) {
                    if (!_loadMore()) {
                        _reportIncompleteBinaryReadRaw(expLen, expLen-left);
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

    // Helper method for reading full contents of a 7-bit (7/8) encoded
    // binary data chunk: starting with leading leading VInt length indicator
    // followed by encoded data
    private final byte[] _read7BitBinaryWithLength() throws JacksonException
    {
        return _read7BitBinary(_readUnsignedVInt());
    }

    private final byte[] _read7BitBinary(final int byteLen) throws JacksonException
    {
        // 20-Mar-2021, tatu [dataformats-binary#260]: avoid eager allocation
        //   for very large content
        if (byteLen > LONGEST_NON_CHUNKED_BINARY) {
            return _finishBinary7BitLong(byteLen);
        }

        final byte[] result = new byte[byteLen];
        final int lastOkPtr = byteLen - 7;
        int ptr = 0;

        // first, read all 7-by-8 byte chunks
        while (ptr <= lastOkPtr) {
            if ((_inputEnd - _inputPtr) < 8) {
                int missing = _tryToLoadToHaveAtLeast(8);
                if (missing > 0) {
                    _reportIncompleteBinaryRead7Bit(byteLen, ptr);
                }
            }
            if (Smile7BitBinaryCodec.decodeChunk(_inputBuffer, _inputPtr, result, ptr)) {
                _inputPtr += 8;
                ptr += 7;
            } else {
                int i1 = (_inputBuffer[_inputPtr++] << 25)
                    + (_inputBuffer[_inputPtr++] << 18)
                    + (_inputBuffer[_inputPtr++] << 11)
                    + (_inputBuffer[_inputPtr++] << 4);
                int x = _inputBuffer[_inputPtr++];
                i1 += x >> 3;
                int i2 = ((x & 0x7) << 21)
                    + (_inputBuffer[_inputPtr++] << 14)
                    + (_inputBuffer[_inputPtr++] << 7)
                    + _inputBuffer[_inputPtr++];
                // Ok: got our 7 bytes, just need to split, copy
                result[ptr++] = (byte)(i1 >> 24);
                result[ptr++] = (byte)(i1 >> 16);
                result[ptr++] = (byte)(i1 >> 8);
                result[ptr++] = (byte)i1;
                result[ptr++] = (byte)(i2 >> 16);
                result[ptr++] = (byte)(i2 >> 8);
                result[ptr++] = (byte)i2;
            }
        }
        // and then leftovers: n+1 bytes to decode n bytes
        int toDecode = (result.length - ptr);
        if (toDecode > 0) {
            if ((_inputEnd - _inputPtr) < (toDecode+1)) {
                int missing = _tryToLoadToHaveAtLeast(toDecode+1);
                if (missing > 0) {
                    _reportIncompleteBinaryRead7Bit(byteLen, ptr);
                }

            }
            int value = _inputBuffer[_inputPtr++];
            for (int i = 1; i < toDecode; ++i) {
                value = (value << 7) + _inputBuffer[_inputPtr++];
                result[ptr++] = (byte) (value >> (7 - i));
            }
            // last byte is different, has remaining 1 - 6 bits, right-aligned
            value <<= toDecode;
            result[ptr] = (byte) (value + _inputBuffer[_inputPtr++]);
        }
        return result;
    }

    protected byte[] _finishBinary7BitLong(final int expLen) throws JacksonException
    {
        // No need to try to use recycled instance since we have much longer content
        // and there is likely less benefit of trying to recycle segments
        try (final ByteArrayBuilder bb = new ByteArrayBuilder(LONGEST_NON_CHUNKED_BINARY >> 1)) {
            // Decode 1k input chunk at a time
            final byte[] buffer = new byte[7 * 128];
            int left = expLen;
            int bufPtr = 0;

            // Main loop for full 7/8 units:
            while (left >= 7) {
                if ((_inputEnd - _inputPtr) < 8) {
                    int missing = _tryToLoadToHaveAtLeast(8);
                    if (missing > 0) {
                        _reportIncompleteBinaryRead7Bit(expLen, bb.size() + bufPtr);
                    }
                }
                if (Smile7BitBinaryCodec.decodeChunk(_inputBuffer, _inputPtr, buffer, bufPtr)) {
                    _inputPtr += 8;
                    bufPtr += 7;
                } else {
                    int i1 = (_inputBuffer[_inputPtr++] << 25)
                            + (_inputBuffer[_inputPtr++] << 18)
                            + (_inputBuffer[_inputPtr++] << 11)
                            + (_inputBuffer[_inputPtr++] << 4);
                    int x = _inputBuffer[_inputPtr++];
                    i1 += x >> 3;
                    int i2 = ((x & 0x7) << 21)
                        + (_inputBuffer[_inputPtr++] << 14)
                        + (_inputBuffer[_inputPtr++] << 7)
                        + _inputBuffer[_inputPtr++];
                    // Ok: got our 7 bytes, just need to split, copy
                    // NOTE: lgtm cannot deduce the checks but a single bounds check IS enough here
                    buffer[bufPtr++] = (byte)(i1 >> 24);
                    buffer[bufPtr++] = (byte)(i1 >> 16); // lgtm [java/index-out-of-bounds]
                    buffer[bufPtr++] = (byte)(i1 >> 8); // lgtm [java/index-out-of-bounds]
                    buffer[bufPtr++] = (byte)i1; // lgtm [java/index-out-of-bounds]
                    buffer[bufPtr++] = (byte)(i2 >> 16); // lgtm [java/index-out-of-bounds]
                    buffer[bufPtr++] = (byte)(i2 >> 8); // lgtm [java/index-out-of-bounds]
                    buffer[bufPtr++] = (byte)i2; // lgtm [java/index-out-of-bounds]
                }
                if (bufPtr >= buffer.length) {
                    bb.write(buffer, 0, bufPtr);
                    bufPtr = 0;
                }
                left -= 7;
            }

            // And then the last one; we know there is room in buffer so:
            // and then leftovers: n+1 bytes to decode n bytes
            if (left > 0) {
                if ((_inputEnd - _inputPtr) < (left+1)) {
                    _loadToHaveAtLeast(left+1);
                }
                int value = _inputBuffer[_inputPtr++];
                for (int i = 1; i < left; ++i) {
                    value = (value << 7) + _inputBuffer[_inputPtr++];
                    buffer[bufPtr++] = (byte) (value >> (7 - i));
                }
                // last byte is different, has remaining 1 - 6 bits, right-aligned
                value <<= left;
                buffer[bufPtr++] = (byte) (value + _inputBuffer[_inputPtr++]);
            }
            if (bufPtr > 0) {
                bb.write(buffer, 0, bufPtr);
            }
            return bb.toByteArray();
        }
    }

    /*
    /**********************************************************************
    /* Internal methods, skipping
    /**********************************************************************
     */

    /**
     * Method called to skip remainders of an incomplete token, when
     * contents themselves will not be needed any more
     */
    protected void _skipIncomplete() throws JacksonException
    {
        _tokenIncomplete = false;
        // Token that failed validation: skip its content (length already read)
        if (_numberLengthFailure != null) {
            _numberLengthFailure = null;
            _skip7BitBinary(_failedNumberByteLength);
            return;
        }
        int tb = _typeAsInt;
        switch (tb >> 5) {
        case 1: // simple literals, numbers
            tb &= 0x1F;
            // next 3 bytes define subtype
            switch (tb >> 2) {
            case 1: // VInt (zigzag)
                // easy, just skip until we see sign bit... (should we try to limit damage?)
                switch (tb & 0x3) {
                case 1: // vlong
                        _skipBytes(4); // min 5 bytes
                        // fall through
                case 0: // vint
                    while (true) {
                        final int end = _inputEnd;
                        final byte[] buf = _inputBuffer;
                        while (_inputPtr < end) {
                                if (buf[_inputPtr++] < 0) {
                                        return;
                                }
                        }
                        _loadMoreGuaranteed();
                    }
                case 2: // big-int
                    // just has binary data
                    _skip7BitBinary();
                    return;
                }
                break;
            case 2: // other numbers
                switch (tb & 0x3) {
                case 0: // float
                    _skipBytes(5);
                    return;
                case 1: // double
                    _skipBytes(10);
                    return;
                case 2: // big-decimal
                    // first, skip scale
                    _readUnsignedVInt();
                    // then length-prefixed binary serialization
                    _skip7BitBinary();
                    return;
                }
                break;
            }
            break;
        case 2: // tiny ASCII
            // fall through
        case 3: // short ASCII
            _skipBytes(1 + (tb & 0x3F));
            return;
        case 4: // tiny unicode
            // fall through
        case 5: // short unicode
            _skipBytes(2 + (tb & 0x3F));
            return;
        case 7:
            tb &= 0x1F;
            // next 3 bytes define subtype
            switch (tb >> 2) {
            case 0: // long variable length ASCII
            case 1: // long variable length unicode
            	/* Doesn't matter which one, just need to find the end marker
            	 * (note: can potentially skip invalid UTF-8 too)
            	 */
            	while (true) {
            	    final int end = _inputEnd;
            	    final byte[] buf = _inputBuffer;
            	    while (_inputPtr < end) {
            	        if (buf[_inputPtr++] == BYTE_MARKER_END_OF_STRING) {
            	            return;
            	        }
            	    }
            	    _loadMoreGuaranteed();
            	}
            	// never gets here
            case 2: // binary, 7-bit
                _skip7BitBinary();
                return;
            case 7: // binary, raw
                _skipBytes(_readUnsignedVInt());
                return;
            }
        }
    	_throwInternal();
    }

    protected void _skipBytes(int len) throws JacksonException
    {
        // 18-Dec-2023, tatu: Sanity check related to some OSS-Fuzz findings:
        if (len < 0) {
            throw _constructReadException("Internal error: _skipBytes() called with negative value: %d",
                    len);
        }
        while (true) {
            int toAdd = Math.min(len, _inputEnd - _inputPtr);
            _inputPtr += toAdd;
            len -= toAdd;
            if (len <= 0) {
                return;
            }
            _loadMoreGuaranteed();
        }
    }

    /**
     * Helper method for skipping length-prefixed binary data
     * section
     */
    protected void _skip7BitBinary() throws JacksonException
    {
        _skip7BitBinary(_readUnsignedVInt());
    }

    private void _skip7BitBinary(int origBytes) throws JacksonException
    {
        final long encBytes = _encoded7BitLength(origBytes);
        // sanity check: not all length markers valid; due to signed int(32)
        // calculations maximum length only 7/8 of 2^31
        if (encBytes > Integer.MAX_VALUE) {
            throw _constructReadException(
                    "Invalid content: invalid 7-bit binary encoded byte length (0x%X) exceeds maximum valid value",
                    origBytes);
        }
        _skipBytes((int) encBytes);
    }

    // Called when declared length of current (number) token fails validation:
    // content is not read but token is left incomplete so that content is skipped
    // when moving to the next token (if caller continues). Returns the failure
    // for caller to throw
    private StreamConstraintsException _recordNumberLengthFailure(int byteLen,
            StreamConstraintsException fail)
    {
        _tokenIncomplete = true;
        _numberLengthFailure = fail;
        _failedNumberByteLength = byteLen;
        return fail;
    }

    // New exception (same message and location) for repeated access to a value
    // whose length failed validation: not the same instance, so that its stack
    // trace is for this access, and changes to the earlier one are not carried
    private StreamConstraintsException _numberLengthFailureAgain()
    {
        final String msg = _numberLengthFailure.getOriginalMessage();
        final TokenStreamLocation loc = _numberLengthFailure.getLocation();
        return (loc == null) ? new StreamConstraintsException(msg)
                : new StreamConstraintsException(msg, loc);
    }

    /*
    /**********************************************************************
    /* Internal methods, UTF8 decoding
    /**********************************************************************
     */

    private final int _decodeUtf8_2(int c) throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int d = (int) _inputBuffer[_inputPtr++];
        if (d >= -64) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        return ((c & 0x1F) << 6) | (d & 0x3F);
    }

    private final int _decodeUtf8_3(int c1) throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        // [dataformats-binary#889]: signed compares of raw bytes (continuation
        // bytes 0x80 - 0xBF are -128 to -65)
        final int d = (int) _inputBuffer[_inputPtr++];
        if (d >= -64) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        int c = ((c1 & 0x0F) << 6) | (d & 0x3F);
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        final int e = (int) _inputBuffer[_inputPtr++];
        if (e >= -64) {
            _reportInvalidOther(e & 0xFF, _inputPtr);
        }
        c = (c << 6) | (e & 0x3F);
        _verifyUTF8_3(c1, d, c, false);
        return c;
    }

    private final int _decodeUtf8_3fast(int c1) throws JacksonException
    {
        final int d = (int) _inputBuffer[_inputPtr++];
        if (d >= -64) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        int c = ((c1 & 0x0F) << 6) | (d & 0x3F);
        final int e = (int) _inputBuffer[_inputPtr++];
        if (e >= -64) {
            _reportInvalidOther(e & 0xFF, _inputPtr);
        }
        c = (c << 6) | (e & 0x3F);
        _verifyUTF8_3(c1, d, c, false);
        return c;
    }

    /**
     * @return Character value <b>minus 0x10000</c>; this so that caller
     *    can readily expand it to actual surrogates
     */
    private final int _decodeUtf8_4(int c1) throws JacksonException
    {
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        final int d = (int) _inputBuffer[_inputPtr++];
        if (d >= -64) {
            _reportInvalidOther(d & 0xFF, _inputPtr);
        }
        int c = ((c1 & 0x07) << 6) | (d & 0x3F);

        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        int e = (int) _inputBuffer[_inputPtr++];
        if (e >= -64) {
            _reportInvalidOther(e & 0xFF, _inputPtr);
        }
        c = (c << 6) | (e & 0x3F);
        if (_inputPtr >= _inputEnd) {
            _loadMoreGuaranteed();
        }
        e = (int) _inputBuffer[_inputPtr++];
        if (e >= -64) {
            _reportInvalidOther(e & 0xFF, _inputPtr);
        }

        // note: won't change it to negative here, since caller
        // already knows it'll need a surrogate
        c = (c << 6) | (e & 0x3F);
        _verifyUTF8_4(c1, d, c, false);
        return c - 0x10000;
    }

    /*
    /**********************************************************************
    /* Internal methods, error reporting
    /**********************************************************************
     */

    protected void _reportInvalidSharedName(int index) throws StreamReadException
    {
        if (_seenNames == null) {
            throw _constructReadException("Encountered shared name reference, even though document header explicitly declared no shared name references are included");
        }
        throw _constructReadException("Invalid shared name reference %d; only got %d names in buffer (invalid content)",
                index, _seenNameCount);
    }

    protected void _reportInvalidSharedStringValue(int index) throws StreamReadException
    {
        if (_seenStringValues == null) {
            throw _constructReadException("Encountered shared text value reference, even though document header did not declare shared text value references may be included");
        }
        throw _constructReadException("Invalid shared text value reference %d; only got %s names in buffer (invalid content)",
                index, _seenStringValueCount);
    }

    protected void _reportIncompleteBinaryReadRaw(int expLen, int actLen) throws StreamReadException
    {
        _reportInvalidEOF(String.format(
" for Binary value (raw): expected %d bytes, only found %d",
                expLen, actLen), currentToken());
    }

    protected void _reportIncompleteBinaryRead7Bit(int expLen, int actLen) throws StreamReadException
    {
        // Calculate number of bytes needed (1 encoded byte expresses 7 payload bits):
        final long encodedLen = _encoded7BitLength(expLen);
        _reportInvalidEOF(String.format(
" for Binary value (7-bit): expected %d payload bytes (from %d encoded), only decoded %d",
                expLen, encodedLen, actLen), currentToken());
    }

    /*
    /**********************************************************************
    /* Internal methods, other
    /**********************************************************************
     */

    private final JsonToken _eofAsNextToken() throws JacksonException {
        if (!_streamReadContext.inRoot()) {
            _handleEOF();
        }
        close();
        return _updateTokenToNull();
    }

    private void createChildArrayContext(final int lineNr, final int colNr) throws JacksonException {
        _streamReadContext = _streamReadContext.createChildArrayContext(lineNr, colNr);
        _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
    }

    private void createChildObjectContext(final int lineNr, final int colNr) throws JacksonException {
        _streamReadContext = _streamReadContext.createChildObjectContext(lineNr, colNr);
        _streamReadConstraints.validateNestingDepth(_streamReadContext.getNestingDepth());
    }
}

