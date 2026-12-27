package tools.jackson.dataformat.avro.deser;

import java.io.*;

import tools.jackson.core.*;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.util.ByteArrayUtil;
import tools.jackson.core.util.ByteArrayBuilder;
import tools.jackson.dataformat.avro.AvroSchema;
import tools.jackson.dataformat.avro.AvroVarHandleUtil;

/**
 * Parser implementation that uses native Jackson avro decoder.
 */
public class JacksonAvroParserImpl extends AvroParserImpl
{
    /**
     * Additionally we can combine UTF-8 decoding info into similar
     * data table.
     * Values indicate "byte length - 1"; meaning -1 is used for
     * invalid bytes, 0 for single-byte codes, 1 for 2-byte codes
     * and 2 for 3-byte codes.
     */
    public final static int[] sUtf8UnitLengths;
    static {
        int[] table = new int[256];
        for (int c = 128; c < 256; ++c) {
            int code;

            // We'll add number of bytes needed for decoding
            // [dataformats-binary#862]: 0xC0/0xC1 only produce overlong forms
            if ((c & 0xE0) == 0xC0 && c >= 0xC2) { // 2 bytes (0x0080 - 0x07FF)
                code = 1;
            } else if ((c & 0xF0) == 0xE0) { // 3 bytes (0x0800 - 0xFFFF)
                code = 2;
            // [dataformats-binary#862]: 0xF5 - 0xF7 only produce > U+10FFFF
            } else if ((c & 0xF8) == 0xF0 && c <= 0xF4) {
                // 4 bytes; double-char with surrogates and all...
                code = 3;
            } else {
                // And -1 seems like a good "universal" error marker...
                code = -1;
            }
            table[c] = code;
        }
        sUtf8UnitLengths = table;
    }

    /**
     * Whether VarHandles are usable on this runtime; probed once at class load.
     * Being {@code static final} lets the branches in {@link #decodeFloat()} and
     * {@link #decodeDouble()} fold away at JIT time.
     *
     * @since 3.3
     */
    private final static boolean _VARHANDLE_AVAILABLE = _checkVarHandleAvailable();

    private static boolean _checkVarHandleAvailable() {
        // NOTE: this call is what first loads `AvroVarHandleUtil`, and that class
        // names `VarHandle` in its field/method signatures. On a runtime lacking
        // `java.lang.invoke.VarHandle` (some Android builds) loading it raises
        // `NoClassDefFoundError` -- an Error, not an Exception -- so `Throwable`
        // is what has to be caught here. Without this guard the failure would
        // propagate out of this class's initializer and make the parser unusable.
        try {
            return AvroVarHandleUtil.isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }


    /*
    /**********************************************************************
    /* Input source config
    /**********************************************************************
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
    /* Life-cycle
    /**********************************************************************
     */

    public JacksonAvroParserImpl(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int avroFeatures, AvroSchema schema,
            InputStream in)
    {
        super(readCtxt, ioCtxt, parserFeatures, avroFeatures, schema);
        _inputStream = in;
        _inputBuffer = ioCtxt.allocReadIOBuffer();
        _inputPtr = 0;
        _inputEnd = 0;
        _bufferRecyclable = true;
    }

    public JacksonAvroParserImpl(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int avroFeatures, AvroSchema schema,
            byte[] data, int offset, int len)
    {
        super(readCtxt, ioCtxt, parserFeatures, avroFeatures, schema);
        _inputStream = null;
        _inputBuffer = data;
        _inputPtr = offset;
        _inputEnd = offset + len;
    }

    @Override
    protected void _releaseBuffers() {
        super._releaseBuffers();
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
    /* Abstract method impls, i/o access
    /**********************************************************************
     */

    @Override
    public Object streamReadInputSource() {
        return _inputStream;
    }

    @Override
    protected void _closeInput() throws IOException {
        if (_inputStream != null) {
            if (_ioContext.isResourceManaged() || isEnabled(StreamReadFeature.AUTO_CLOSE_SOURCE)) {
                _inputStream.close();
            }
            _inputStream = null;
        }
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

    /*
    /**********************************************************************
    /* Abstract method impls, traversal
    /**********************************************************************
     */

    // !!! TODO: optimize
    @Override
    public String nextStringValue() throws JacksonException {
        if (nextToken() == JsonToken.VALUE_STRING) {
            return _textBuffer.contentsAsString();
        }
        return null;
    }

    /*
    /**********************************************************************
    /* Abstract method impls, text
    /**********************************************************************
     */

    @Override
    public boolean hasStringCharacters() {
        if (_currToken == JsonToken.VALUE_STRING) { return true; } // usually true
        // name might be copied but...
        return false;
    }

    @Override
    public String getString() throws JacksonException
    {
        JsonToken t = _currToken;
        if (t == JsonToken.VALUE_STRING) {
            return _textBuffer.contentsAsString();
        }
        if (t == JsonToken.PROPERTY_NAME) {
            return _avroContext.currentName();
        }
        if (t != null) {
            if (t.isNumeric()) {
                return _getNumberValue().toString();
            }
            return _currToken.asString();
        }
        return null;
    }

    @Override
    public int getString(Writer writer) throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            try {
                return _textBuffer.contentsToWriter(writer);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
        }
        // [dataformats-binary#845]: only String values are held as-is;
        // others (numbers, names, markers) go via `getString()`
        return super.getString(writer);
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding int
    /**********************************************************************
     */

    @Override
    public JsonToken decodeIntToken() throws IOException {
        _numberInt = decodeInt();
        _numTypesValid = NR_INT;
        return JsonToken.VALUE_NUMBER_INT;
    }

    @Override
    public final int decodeInt() throws IOException
    {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 5) {
            return _decodeIntSlow();
        }
        final byte[] buf = _inputBuffer;
        int b = buf[ptr++];
        int i = b & 0x7F;
        if (b < 0) {
            b = buf[ptr++];
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = buf[ptr++];
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = buf[ptr++];
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        b = buf[ptr++];
                        if (b < 0) {
                            _inputPtr = ptr;
                            _reportInvalidNegative(b);
                        }
                        i += (b << 28);
                    }
                }
            }
        }
        _inputPtr = ptr;
        // and final part: Zigzag decode
        return (i >>> 1) ^ (-(i & 1));
    }

    public int _decodeIntSlow() throws IOException {
        int b = _nextByteGuaranteed();
        int i = b & 0x7F;
        if (b < 0) {
            b = _nextByteGuaranteed();
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = _nextByteGuaranteed();
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = _nextByteGuaranteed();
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        b = _nextByteGuaranteed();
                        if (b < 0) {
                            _reportInvalidNegative(b);
                        }
                        i += (b << 28);
                    }
                }
            }
        }
        // and final part: Zigzag decode
        return (i >>> 1) ^ (-(i & 1));
    }

    @Override
    public void skipInt() throws IOException
    {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 5) {
            _skipIntSlow();
            return;
        }
        final byte[] buf = _inputBuffer;
        if (buf[ptr++] < 0) {
            if (buf[ptr++] < 0) {
                if (buf[ptr++] < 0) {
                    if (buf[ptr++] < 0) {
                        int b = buf[ptr++];
                        if (b < 0) {
                            _inputPtr = ptr;
                            _reportInvalidNegative(b);
                        }
                    }
                }
            }
        }
        _inputPtr = ptr;
    }

    public void _skipIntSlow() throws IOException {
        if (_nextByteGuaranteed() < 0) {
            if (_nextByteGuaranteed() < 0) {
                if (_nextByteGuaranteed() < 0) {
                    if (_nextByteGuaranteed() < 0) {
                        int b = _nextByteGuaranteed();
                        if (b < 0) {
                            _reportInvalidNegative(b);
                        }
                    }
                }
            }
        }
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding long
    /**********************************************************************
     */

    @Override
    public JsonToken decodeLongToken() throws IOException {
        _numberLong = decodeLong();
        _numTypesValid = NR_LONG;
        return JsonToken.VALUE_NUMBER_INT;
    }

    @Override
    public long decodeLong() throws IOException {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 10) {
            return _decodeLongSlow();
        }
        final byte[] buf = _inputBuffer;
        // inline handling of first 4 bytes (for 28-bits of content)
        int b = buf[ptr++];
        int i = b & 0x7F;
        if (b < 0) {
            b = buf[ptr++];
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = buf[ptr++];
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = buf[ptr++];
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        return _decodeLong2(ptr, i);
                    }
                }
            }
        }
        _inputPtr = ptr;
        // should be ok to zigzag as int, then sign-extend
        i = (i >>> 1) ^ (-(i & 1));
        return i;
    }

    private long _decodeLong2(int ptr, long lo) throws IOException
    {
        final byte[] buf = _inputBuffer;
        // then next 28 bits (altogether 8 bytes)
        int b = buf[ptr++];
        int i = b & 0x7F;
        if (b < 0) {
            b = buf[ptr++];
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = buf[ptr++];
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = buf[ptr++];
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        // Ok 56-bits gone... still going strong!
                        b = buf[ptr++];
                        int inner = b & 0x7F;
                        if (b < 0) {
                            b = buf[ptr++];
                            if (b < 0) {
                                _inputPtr = ptr;
                                _reportInvalidNegative(b);
                            }
                            inner |= ((b & 0x1) << 7);
                        }
                        lo |= (((long) inner) << 56);
                    }
                }
            }
        }
        _inputPtr = ptr;
        lo |= (((long) i) << 28);
        return (lo >>> 1) ^ (-(lo & 1));
    }

    public long _decodeLongSlow() throws IOException {
        int b = _nextByteGuaranteed();
        int i = b & 0x7F;
        if (b < 0) {
            b = _nextByteGuaranteed();
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = _nextByteGuaranteed();
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = _nextByteGuaranteed();
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        return _decodeLongSlow2(i);
                    }
                }
            }
        }
        i = (i >>> 1) ^ (-(i & 1));
        return i;
    }

    private long _decodeLongSlow2(long lo) throws IOException
    {
        // then next 28 bits (altogether 8 bytes)
        int b = _nextByteGuaranteed();
        int i = b & 0x7F;
        if (b < 0) {
            i &= 0x7F;
            b = _nextByteGuaranteed();
            i += ((b & 0x7F) << 7);
            if (b < 0) {
                b = _nextByteGuaranteed();
                i += ((b & 0x7F) << 14);
                if (b < 0) {
                    b = _nextByteGuaranteed();
                    i += ((b & 0x7F) << 21);
                    if (b < 0) {
                        // Ok 56-bits gone... still going strong!
                        lo |= (((long) i) << 28);
                        b = _nextByteGuaranteed();
                        i = b & 0x7F;
                        if (b < 0) {
                            b = _nextByteGuaranteed();
                            if (b < 0) {
                                _reportInvalidNegative(b);
                            }
                            i |= (b << 7);
                        }
                        lo |= (((long) i) << 56);
                        return (lo >>> 1) ^ (-(lo & 1));
                    }
                }
            }
        }
        lo |= (((long) i) << 28);
        return (lo >>> 1) ^ (-(lo & 1));
    }

    @Override
    public void skipLong() throws IOException {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 10) {
            _skipLongSlow();
            return;
        }
        final byte[] buf = _inputBuffer;
        int b = buf[ptr++];
        if (b < 0) {
            // NOTE: at least 10 bytes available, so can read directly from buffer
            //   (must not use `_nextByteGuaranteed()`: `_inputPtr` not yet updated)
            int maxLeft = 9;
            do {
                b = buf[ptr++];
            } while ((--maxLeft > 0) && (b < 0));
            if (b < 0) {
                _inputPtr = ptr;
                _reportInvalidNegative(b);
            }
        }
        _inputPtr = ptr;
    }

    public void _skipLongSlow() throws IOException {
        if (_nextByteGuaranteed() < 0) {
            int maxLeft = 9;
            int b;
            do {
                b = _nextByteGuaranteed();
            } while ((--maxLeft > 0) && (b < 0));
            if (b < 0) {
                _reportInvalidNegative(b);
            }
        }
    }
    
    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding float/double
    /**********************************************************************
     */

    @Override
    public JsonToken decodeFloat() throws IOException {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 4) {
            _loadToHaveAtLeast(4);
            ptr = _inputPtr;
        }
        final byte[] buf = _inputBuffer;
        _inputPtr = ptr+4;
        // Avro encodes float as little-endian IEEE-754
        final int i;
        if (_VARHANDLE_AVAILABLE) {
            i = AvroVarHandleUtil.getIntLE(buf, ptr);
        } else {
            i = ByteArrayUtil.getIntLE(buf, ptr);
        }
        _numberFloat = Float.intBitsToFloat(i);
        _numTypesValid = NR_FLOAT;
        return JsonToken.VALUE_NUMBER_FLOAT;
    }

    @Override
    public void skipFloat() throws IOException {
        _skip(4);
    }

    @Override
    public JsonToken decodeDouble() throws IOException {
        int ptr = _inputPtr;
        if ((_inputEnd - ptr) < 8) {
            _loadToHaveAtLeast(8);
            ptr = _inputPtr;
        }
        final byte[] buf = _inputBuffer;
        _inputPtr = ptr+8;
        // Avro encodes double as little-endian IEEE-754
        final long l;
        if (_VARHANDLE_AVAILABLE) {
            l = AvroVarHandleUtil.getLongLE(buf, ptr);
        } else {
            l = ByteArrayUtil.getLongLE(buf, ptr);
        }
        _numberDouble = Double.longBitsToDouble(l);
        _numTypesValid = NR_DOUBLE;
        return JsonToken.VALUE_NUMBER_FLOAT;
    }

    @Override
    public void skipDouble() throws IOException {
        _skip(8);
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding Strings
    /**********************************************************************
     */

    @Override
    public JsonToken decodeStringToken() throws IOException {
        decodeString();
        return JsonToken.VALUE_STRING;
    }

    @Override
    public void decodeString() throws IOException {
        _decodeString(false);
    }

    // [dataformats-binary#862]: `isName` only used for error reporting
    private void _decodeString(boolean isName) throws IOException {
        int len = decodeInt();
        if (len <= 0) {
            if (len < 0) {
                throw _constructReadException("Invalid length indicator for String: %d", len);
            }
            _textBuffer.resetWithEmpty();
            return;
        }

        if (len > (_inputEnd - _inputPtr)) {
            _validateValueLength(len);
            // or if not, could we read?
            if (len >= _inputBuffer.length) {
                // If not enough space, need handling similar to chunked
                _finishLongString(len, isName);
                return;
            }
            _loadToHaveAtLeast(len);
        }
        // offline for better optimization
        _finishShortString(len, isName);
    }

    @Override
    public void skipString() throws IOException {
        int len = decodeInt();
        if (len <= 0) {
            if (len < 0) {
                throw _constructReadException("Invalid length indicator for String: %d", len);
            }
            return;
        }
        _validateValueLength(len);
        _skip(len);
    }

    private final String _finishShortString(int len, boolean isName) throws IOException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        if (outBuf.length < len) { // one minor complication
            outBuf = _textBuffer.expandCurrentSegment(len);
        }
        
        int outPtr = 0;
        int inPtr = _inputPtr;
        _inputPtr += len;
        final byte[] inputBuf = _inputBuffer;
        final int end = inPtr + len;
        // Let's actually do a tight loop for ASCII first:
        int i;
        while ((i = inputBuf[inPtr]) >= 0) {
            outBuf[outPtr++] = (char) i;
            if (++inPtr == end) {
                return _textBuffer.setCurrentAndReturn(outPtr);
            }
        }

        final int[] codes = sUtf8UnitLengths;
        // [dataformats-binary#862]: validate continuation bytes and code points with
        //   as few instructions as possible (each one costs measurably for CJK text):
        //   compare signed bytes (continuation bytes 0x80 - 0xBF are -128 to -65) and
        //   check lead bytes that may start overlong/surrogate/too big sequences
        do {
            i = inputBuf[inPtr++] & 0xFF;
            final int code = codes[i];
            if (code == 0) { // still optimized for ASCII
                outBuf[outPtr++] = (char) i;
                continue;
            }
            if ((inPtr + code) > end) { // truncated sequence
                _reportInvalidUTF8InShortText(end - len, len, isName);
            }
            switch (code) {
            case 1:
                {
                    final int d = inputBuf[inPtr++];
                    // (no overlong check needed: lead bytes 0xC0/0xC1 rejected via `sUtf8UnitLengths`)
                    if (d >= -64) {
                        _reportInvalidUTF8InShortText(end - len, len, isName);
                    }
                    i = ((i & 0x1F) << 6) | (d & 0x3F);
                }
                break;
            case 2:
                {
                    final int d = inputBuf[inPtr++];
                    final int e = inputBuf[inPtr++];
                    if ((d >= -64) || (e >= -64)
                            // 0xE0 needs 0xA0+ (else overlong), 0xED below 0xA0 (else surrogate)
                            || ((i == 0xE0) && (d < -96)) || ((i == 0xED) && (d >= -96))) {
                        _reportInvalidUTF8InShortText(end - len, len, isName);
                    }
                    i = ((i & 0x0F) << 12) | ((d & 0x3F) << 6) | (e & 0x3F);
                }
                break;
            case 3:
                {
                    final int d = inputBuf[inPtr++];
                    final int e = inputBuf[inPtr++];
                    final int f = inputBuf[inPtr++];
                    if ((d >= -64) || (e >= -64) || (f >= -64)
                            // 0xF0 needs 0x90+ (else overlong), 0xF4 below 0x90 (else > U+10FFFF)
                            || ((i == 0xF0) && (d < -112)) || ((i == 0xF4) && (d >= -112))) {
                        _reportInvalidUTF8InShortText(end - len, len, isName);
                    }
                    i = ((i & 0x07) << 18) | ((d & 0x3F) << 12) | ((e & 0x3F) << 6) | (f & 0x3F);
                }
                // note: this is the codepoint value; need to split, too
                i -= 0x10000;
                outBuf[outPtr++] = (char) (0xD800 | (i >> 10));
                i = 0xDC00 | (i & 0x3FF);
                break;
            default: // invalid lead byte
                _reportInvalidUTF8InShortText(end - len, len, isName);
            }
            outBuf[outPtr++] = (char) i;
        } while (inPtr < end);
        return _textBuffer.setCurrentAndReturn(outPtr);
    }

    // [dataformats-binary#862]: Called when `_finishShortString()` found a problem:
    //   decodes text again with validating long-text decoder (all bytes are in
    //   buffer) to report the first problem. Never returns normally.
    private void _reportInvalidUTF8InShortText(int startPtr, int len, boolean isName)
        throws IOException
    {
        _inputPtr = startPtr;
        try {
            _finishLongString(len, isName);
            // Should not get here, but just in case
            _reportInvalidUTF8("malformed sequence", isName);
        } finally {
            // Leave parser after String (as with valid content) so that
            // parsing may continue with the next value
            _inputPtr = startPtr + len;
        }
    }

    private final void _finishLongString(int len, boolean isName) throws IOException
    {
        char[] outBuf = _textBuffer.emptyAndGetCurrentSegment();
        int outPtr = 0;
        final int[] codes = sUtf8UnitLengths;
        int outEnd = outBuf.length;

        while (--len >= 0) {
            int c = _nextByteGuaranteed() & 0xFF;
            int code = codes[c];
            if (code == 0 && outPtr < outEnd) {
                outBuf[outPtr++] = (char) c;
                continue;
            }
            if (code < 0) {
                _reportInvalidUTF8("unexpected byte 0x"+Integer.toHexString(c), isName);
            }
            if ((len -= code) < 0) {
                _reportInvalidUTF8("truncated "+(code+1)+"-byte sequence at end of text", isName);
            }
            
            switch (code) {
            case 0:
                break;
            case 1: // 2-byte UTF
                {
                    int d = _nextByteGuaranteed();
                    if ((d & 0xC0) != 0x080) {
                        _reportInvalidContinuation(d, isName);
                    }
                    // (no overlong check needed: lead bytes 0xC0/0xC1 rejected above)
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
            default: // invalid lead bytes (code -1) already reported above
                _throwInternal();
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
        _streamReadConstraints.validateStringLength(_textBuffer.size());
    }

    private final int _decodeUTF8_3(int c1, boolean isName) throws IOException
    {
        c1 &= 0x0F;
        int d = _nextByteGuaranteed();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName);
        }
        int c = (c1 << 6) | (d & 0x3F);
        d = _nextByteGuaranteed();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8(c, 3, isName);
        return c;
    }

    private final int _decodeUTF8_4(int c, boolean isName) throws IOException
    {
        int d = _nextByteGuaranteed();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName);
        }
        c = ((c & 0x07) << 6) | (d & 0x3F);
        d = _nextByteGuaranteed();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName);
        }
        c = (c << 6) | (d & 0x3F);
        d = _nextByteGuaranteed();
        if ((d & 0xC0) != 0x080) {
            _reportInvalidContinuation(d, isName);
        }
        c = (c << 6) | (d & 0x3F);
        _verifyUTF8(c, 4, isName);
        return c - 0x10000;
    }

    // [dataformats-binary#862]: Decoded code point must use the shortest form,
    //   must not be a surrogate and must be at most U+10FFFF (RFC 3629).
    //   No check needed for 2-byte sequences: overlong lead bytes 0xC0/0xC1
    //   are rejected via `sUtf8UnitLengths`.
    private void _verifyUTF8(int ch, int byteCount, boolean isName) throws JacksonException
    {
        if (byteCount == 3) {
            if (ch < 0x800) {
                _reportInvalidUTF8("overlong 3-byte encoding of 0x"+Integer.toHexString(ch), isName);
            }
            if ((ch & 0xF800) == 0xD800) {
                _reportInvalidUTF8("Illegal surrogate character 0x"+Integer.toHexString(ch), isName);
            }
        } else if (byteCount == 4) {
            if (ch < 0x10000) {
                _reportInvalidUTF8("overlong 4-byte encoding of 0x"+Integer.toHexString(ch), isName);
            }
            if (ch > Character.MAX_CODE_POINT) {
                _reportInvalidUTF8("code point 0x"+Integer.toHexString(ch)+" beyond U+10FFFF",
                        isName);
            }
        }
    }

    private void _reportInvalidUTF8(String problem, boolean isName) throws JacksonException {
        _reportError(isName ? ("Invalid UTF-8 in Object property name: "+problem)
                : ("Invalid UTF-8: "+problem));
    }

    private void _reportInvalidContinuation(int b, boolean isName) throws JacksonException {
        _reportInvalidUTF8("bad continuation byte 0x"+Integer.toHexString(b & 0xFF), isName);
    }
    
    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding Bytes
    /**********************************************************************
     */

    @Override
    public JsonToken decodeBytes() throws IOException {
        int len = decodeInt();
        if (len <= 0) {
            if (len < 0) {
                _reportError("Invalid length indicator for Bytes: "+len);
            }
            _binaryValue = NO_BYTES;
        } else {
            _validateValueLength(len);
            _binaryValue = _readBytes(len);
        }
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * Helper method for reading a {@code bytes} or {@code fixed} value of given length: allocates
     * the full result buffer up front only if content is already buffered, or
     * length is modest; otherwise reads content in chunks, so that truncated
     * content is reported before a buffer of the declared length is allocated.
     *
     * @since 2.18.12
     */
    private final byte[] _readBytes(final int len) throws IOException
    {
        if ((len <= LONGEST_NON_CHUNKED_BINARY_READ) || (len <= (_inputEnd - _inputPtr))) {
            byte[] b = new byte[len];
            // this is simple raw read, safe to use:
            _read(b, 0, len);
            return b;
        }
        final ByteArrayBuilder bb = _getByteArrayBuilder();
        int left = len;
        while (left > 0) {
            int avail = _inputEnd - _inputPtr;
            if (avail <= 0) {
                if (!_loadMore()) {
                    _reportError("Needed to read "+len+" bytes, reached end-of-input after reading "+(len - left));
                }
                continue;
            }
            int count = Math.min(avail, left);
            bb.write(_inputBuffer, _inputPtr, count);
            _inputPtr += count;
            left -= count;
        }
        return bb.toByteArray();
    }

    @Override
    public void skipBytes() throws IOException {
        int len = decodeInt();
        if (len <= 0) {
            if (len < 0) {
                _reportError("Invalid length indicator for Bytes: "+len);
            }
            _binaryValue = NO_BYTES;
        } else {
            _validateValueLength(len);
            _skip(len);
        }
    }

    @Override
    public JsonToken decodeFixed(int size) throws IOException {
        _validateValueLength(size);
        _binaryValue = _readBytes(size);
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    @Override
    public void skipFixed(int size) throws IOException {
        _validateValueLength(size);
        _skip(size);
    }

    /**
     * Helper method for checking that length of a value about to be read (or skipped)
     * will not push total document length past maximum allowed: needed to avoid
     * allocating (or reading) content that would fail the check in any case.
     *
     * @since 2.18.11
     */
    private final void _validateValueLength(long len) throws IOException {
        long total = _currInputProcessed + _inputPtr + len;
        if (total < 0L) { // overflow for huge `len`
            total = Long.MAX_VALUE;
        }
        _streamReadConstraints.validateDocumentLength(total);
    }

    private final void _read(byte[] target, int offset, int len) throws IOException
    {
        int ptr = _inputPtr;
        int available = _inputEnd - ptr;
        if (len <= available) { // already got it all?
            System.arraycopy(_inputBuffer, ptr, target, offset, len);
            _inputPtr = ptr + len;
            return;
        }
        // only had some, copy whatever there is
        System.arraycopy(_inputBuffer, ptr, target, offset, available);
        _inputPtr = ptr + available;
        offset += available;
        int left = len - available;
        // [dataformats-binary#819]: no input stream (closed, or non-stream input source)
        if (_inputStream == null) {
            _reportError("Needed to read "+len+" bytes, reached end-of-input after reading "+available);
        }
        // 18-Sep-2026, tatu: [dataformats-binary#785] Bytes read directly from
        //    input source bypass `_loadMore()` so need explicit accounting
        _markBufferConsumed();
        // and rest we can read straight from input
        do {
            int count;
            try {
                count = _inputStream.read(target, offset, left);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (count <= 0) {
                _reportError("Needed to read "+len+" bytes, reached end-of-input after reading "+(len - left));
            }
            offset += count;
            left -= count;
            _currInputProcessed += count;
            _streamReadConstraints.validateDocumentLength(_currInputProcessed);
        } while (left > 0);
    }

    /**
     * Helper method for skipping up to specified number of bytes from the underlying
     * input source.
     *<p>
     * Note that {@link InputStream#skip} is allowed to return 0 without being at
     * end-of-input -- and some implementations never skip anything -- so a zero
     * return can not be taken to mean end-of-input: reading is used to both make
     * progress and to find out whether end-of-input was actually reached.
     * Skipped content is read in the (already consumed) input buffer and discarded.
     *
     * @return Number of bytes skipped; 0 or less to indicate end-of-input
     *
     * @since 2.18.11
     */
    private final long _skipFromInput(long left) throws IOException
    {
        try {
            long skipped = _inputStream.skip(left);
            if (skipped > 0L) {
                return skipped;
            }
            int toRead = (int) Math.min(left, _inputBuffer.length);
            return _inputStream.read(_inputBuffer, 0, toRead);
        } catch (IOException e) {
            throw _wrapIOFailure(e);
        }
    }

    private final void _skip(int len) throws IOException
    {
        if (len < 0) { // would move input pointer backwards
            _reportError("Invalid (negative) number of bytes to skip: "+len);
        }
        int ptr = _inputPtr;
        int available = _inputEnd - ptr;
        int left = len - available;
        if (left <= 0) {
            _inputPtr = ptr + len;
            return;
        }
        _inputPtr = _inputEnd; // mark all used, whatever it was
        if (_inputStream != null) {
            // 18-Sep-2026, tatu: [dataformats-binary#785] Bytes skipped directly from
            //    input source bypass `_loadMore()` so need explicit accounting
            _markBufferConsumed();
            do {
                long skipped = _skipFromInput(left);
                if (skipped <= 0L) { // real end-of-input
                    break;
                }
                left -= (int) skipped;
                _currInputProcessed += skipped;
                _streamReadConstraints.validateDocumentLength(_currInputProcessed);
            } while (left > 0);
        }
        if (left > 0) {
            _reportError("Only able to skip "+(len-left)+" bytes before end-of-input (needed "+len+")");
        }
    }

    private final void _skipL(long len) throws IOException
    {
        if (len < 0L) { // would move input pointer backwards
            _reportError("Invalid (negative) number of bytes to skip: "+len);
        }
        int ptr = _inputPtr;
        int available = _inputEnd - ptr;
        long left = len - available;
        if (left <= 0L) {
            _inputPtr = ptr + (int)  len;
            return;
        }
        _inputPtr = _inputEnd; // mark all used, whatever it was
        if (_inputStream != null) {
            // 18-Sep-2026, tatu: [dataformats-binary#785] Bytes skipped directly from
            //    input source bypass `_loadMore()` so need explicit accounting
            _markBufferConsumed();
            do {
                long skipped = _skipFromInput(left);
                if (skipped <= 0L) { // real end-of-input
                    break;
                }
                left -= skipped;
                _currInputProcessed += skipped;
                _streamReadConstraints.validateDocumentLength(_currInputProcessed);
            } while (left > 0L);
        }
        if (left > 0L) {
            _reportError("Only able to skip "+(len-left)+" bytes before end-of-input (needed "+len+")");
        }
    }
    
    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding Arrays
    /**********************************************************************
     */

    @Override
    public long decodeArrayStart() throws IOException {
        return _decodeChunkLength();
    }

    @Override
    public long decodeArrayNext() throws IOException {
        return _decodeChunkLength();
    }

    @Override
    public long skipArray() throws IOException {
        return _skipChunkElements(false);
    }

    // used for Arrays and Maps, first and other chunks
    private final long _decodeChunkLength() throws IOException {
        long result = decodeLong();
        if (result < 0) {
            _verifyNegativeItemCount(result);
            skipLong(); // Consume byte-count if present
            result = -result;
        }
        return result;
    }

    // used for skipping Arrays and Maps (all chunks): block item count is a `long`,
    // and negative count is followed by byte size of the block
    private long _skipChunkElements(boolean isMap) throws IOException {
        long result = decodeLong();
        while (result < 0L) {
            _verifyNegativeItemCount(result);
            long bytecount = decodeLong();
            if (bytecount < 0L) {
                _reportError("Invalid byte size for Array/Map block: "+bytecount);
            }
            // Every Map entry has a key, at least 1 byte (length): Array elements may
            // be zero-length (like `null`s) so no similar check is possible for Arrays
            if (isMap && (bytecount < -result)) {
                _reportError("Invalid byte size for Map block: "+bytecount
                        +" (less than entry count "+(-result)+")");
            }
            _validateValueLength(bytecount);
            _skipL(bytecount);
            result = decodeLong();
        }
        return result;
    }

    // `Long.MIN_VALUE` cannot be negated into valid (positive) item count
    private void _verifyNegativeItemCount(long count) throws IOException {
        if (count == Long.MIN_VALUE) {
            _reportError("Invalid item count for Array/Map block: "+count);
        }
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding Maps
    /**********************************************************************
     */

    @Override
    public String decodeMapKey() throws IOException {
        _decodeString(true);
        return _textBuffer.contentsAsString();
    }

    @Override
    public long decodeMapStart() throws IOException {
        return _decodeChunkLength();
    }

    @Override
    public long decodeMapNext() throws IOException {
        return _decodeChunkLength();
    }

    @Override
    public long skipMap() throws IOException {
        return _skipChunkElements(true);
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: misc
    /**********************************************************************
     */

    @Override
    public JsonToken decodeBoolean() throws IOException {
        int b = _nextByteGuaranteed();
        // As per Avro default impl: only `1` recognized as true (unlike
        // "C-style" 0 == false, others true)
        return (b == 1) ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE;
    }

    @Override
    public void skipBoolean() throws IOException {
        _skipByteGuaranteed();
    }

    @Override
    public int decodeIndex() throws IOException {
        return (_branchIndex = decodeInt());
    }

    @Override
    public int decodeEnum() throws IOException {
        return (_enumIndex = decodeInt());
    }

    @Override
    public boolean checkInputEnd() throws IOException {
        if (_closed) {
            return true;
        }
        if (_inputPtr < _inputEnd) {
            return false;
        }
        return !_loadMore();
    }

    /*
    /**********************************************************************
    /* Low-level methods: setting values from defaults
    /**********************************************************************
     */

    @Override
    protected JsonToken setString(String str) throws IOException {
        _textBuffer.resetWithString(str);
        return JsonToken.VALUE_STRING;
    }

    /*
    /**********************************************************************
    /* Low-level reading, other
    /**********************************************************************
     */

    private final byte _nextByteGuaranteed() throws IOException
    {
        int ptr = _inputPtr;
        if (ptr < _inputEnd) {
            byte b = _inputBuffer[ptr];
            _inputPtr = ptr+1;
            return b;
        }
        return _nextByteGuaranteed2();
    }

    private final byte _nextByteGuaranteed2() throws IOException
    {
        if (!_loadMore()) { _reportInvalidEOF(); }
        return _inputBuffer[_inputPtr++];
    }

    protected final void _loadMoreGuaranteed() throws IOException {
        if (!_loadMore()) { _reportInvalidEOF(); }
    }

    private final void _skipByteGuaranteed() throws IOException
    {
        int ptr = _inputPtr;
        if (ptr < _inputEnd) {
            _inputPtr = ptr+1;
            return;
        }
        _loadMoreGuaranteed();
        _inputPtr += 1;
    }

    /**
     * Helper method called when the input buffer has been fully consumed and
     * content will next be read (or skipped) straight from the underlying
     * {@link java.io.InputStream}, bypassing the buffer: needs to flush the
     * buffered byte count into {@code _currInputProcessed} so that both location
     * information and document length checks remain accurate.
     *
     * @since 2.18.11
     */
    protected final void _markBufferConsumed() {
        _currInputProcessed += _inputEnd;
        _inputPtr = _inputEnd = 0;
    }

    protected final boolean _loadMore() throws IOException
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
     * input buffer, possible moving existing data around if necessary
     */
    protected final void _loadToHaveAtLeast(int minAvailable) throws IOException
    {
        // Need to move remaining data in front?
        int amount = _inputEnd - _inputPtr;
        _currInputProcessed += _inputPtr;
        _streamReadConstraints.validateDocumentLength(_currInputProcessed);
        if (_inputPtr > 0) {
            if (amount > 0) {
                //_currInputRowStart -= _inputPtr;
                System.arraycopy(_inputBuffer, _inputPtr, _inputBuffer, 0, amount);
                _inputEnd = amount;
            } else {
                _inputEnd = 0;
            }
        }
        _inputPtr = 0;
        // No input stream, no leading (either we are closed, or have non-stream input source)
        if (_inputStream == null) {
            _reportError("Needed to read %d bytes, reached end-of-input", minAvailable);
            return; // never gets here, but sec tools complain without
        }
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
                _reportError("Needed to read %d bytes, missed %d before end-of-input",
                        minAvailable, minAvailable);
            }
            _inputEnd += count;
        }
    }

    private void _reportInvalidNegative(int v) throws JacksonException
    {
        _reportError("Invalid negative byte %x at end of VInt", v);
    }
}
