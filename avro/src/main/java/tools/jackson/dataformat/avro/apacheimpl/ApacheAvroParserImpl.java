package tools.jackson.dataformat.avro.apacheimpl;

import java.io.*;
import java.nio.charset.StandardCharsets;

import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.DecoderFactory;

import tools.jackson.core.*;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.util.ByteArrayBuilder;
import tools.jackson.dataformat.avro.AvroSchema;
import tools.jackson.dataformat.avro.AvroReadFeature;
import tools.jackson.dataformat.avro.deser.AvroParserImpl;

/**
 * Parser implementation that uses decoder from Apache Avro lib,
 * instead of Jackson native Avro decoder.
 */
public class ApacheAvroParserImpl extends AvroParserImpl
{
    /*
    /**********************************************************
    /* Configuration
    /**********************************************************
     */

    /**
     * @since 2.16
     */
    protected final static DecoderFactory DECODER_FACTORY = DecoderFactory.get();

    /**
     * @since 2.16
     */
    protected ApacheCodecRecycler _apacheCodecRecycler;

    /*
    /**********************************************************************
    /* Input source config
    /**********************************************************************
     */

    protected InputStream _inputStream;

    /**
     * Non-null only for non-buffering {@link InputStream} input, where Apache's
     * direct decoder cannot answer {@code isEnd()}.
     */
    protected final PushbackInputStream _pushbackInput;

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
    /* Helper objects
    /**********************************************************************
     */

    /**
     * Actual decoder in use, possible same as <code>_rootDecoder</code>, but
     * not necessarily, in case of different reader/writer schema in use.
     */
    protected BinaryDecoder _decoder;

    /**
     * Wrapper counting bytes pulled from the source, if a document length limit is
     * configured; {@code null} if not, or for fixed-buffer input.
     *
     * @since 3.1.7
     */
    protected final LengthCheckingInputStream _lengthCheckingInput;

    /**
     * Whether decoder buffers (and hence reads ahead of the decoding position).
     *
     * @since 3.1.7
     */
    protected final boolean _bufferingDecoder;

    /**
     * We need to keep track of text values.
     */
    protected String _textValue;

    /*
    /**********************************************************************
    /* Life-cycle
    /**********************************************************************
     */

    public ApacheAvroParserImpl(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int avroFeatures,
            ApacheCodecRecycler apacheCodecRecycler,
            AvroSchema schema,
            InputStream in)
    {
        super(readCtxt, ioCtxt, parserFeatures, avroFeatures, schema);
        _inputStream = in;
        _inputBuffer = ioCtxt.allocReadIOBuffer();
        _inputPtr = 0;
        _inputEnd = 0;
        _bufferRecyclable = true;
        _apacheCodecRecycler = apacheCodecRecycler;

        final boolean buffering = AvroReadFeature.AVRO_BUFFERING.enabledIn(avroFeatures);
        // [dataformats-binary#785] Apache decoder does its own buffering, so document
        // length constraint has to be applied by counting bytes it pulls from the stream.
        // Mid-value that count runs ahead of the decoding position by up to the buffer
        // size, so the in-stream check allows that much slack, to avoid failing a caller
        // for content it has not decoded; [dataformats-binary#806] then checks the exact
        // decoding position at every token boundary, where it can be determined
        if (_streamReadConstraints.hasMaxDocumentLength()) {
            LengthCheckingInputStream lengthChecking = new LengthCheckingInputStream(in,
                    _streamReadConstraints,
                    buffering ? DECODER_FACTORY.getConfiguredBufferSize() : 0);
            _lengthCheckingInput = lengthChecking;
            in = lengthChecking;
        } else {
            _lengthCheckingInput = null;
        }
        _bufferingDecoder = buffering;
        if (buffering) {
            _pushbackInput = null;
        } else {
            _pushbackInput = new PushbackInputStream(in, 1);
        }
        BinaryDecoder decoderToReuse = apacheCodecRecycler.acquireDecoder();
        _decoder = buffering
                ? DECODER_FACTORY.binaryDecoder(in, decoderToReuse)
                : DECODER_FACTORY.directBinaryDecoder(_pushbackInput, decoderToReuse);
    }

    public ApacheAvroParserImpl(ObjectReadContext readCtxt, IOContext ioCtxt,
            int parserFeatures, int avroFeatures,
            ApacheCodecRecycler apacheCodecRecycler,
            AvroSchema schema,
            byte[] buffer, int offset, int len)
    {
        super(readCtxt, ioCtxt, parserFeatures, avroFeatures, schema);
        _inputStream = null;
        _pushbackInput = null;
        _apacheCodecRecycler = apacheCodecRecycler;
        // fixed buffer: length validated up front by factory, nothing to count
        _lengthCheckingInput = null;
        _bufferingDecoder = true;
        BinaryDecoder decoderToReuse = apacheCodecRecycler.acquireDecoder();
        _decoder = DECODER_FACTORY.binaryDecoder(buffer, offset, len, decoderToReuse);
    }

    /**
     * [dataformats-binary#806]: at a token boundary the decoder is in a stable state, so
     * the exact decoding position can be determined -- bytes pulled from the source, less
     * what the decoder still holds buffered -- and the document length limit applied to
     * that rather than to the read-ahead-inflated raw count.
     *
     * @since 3.1.7
     */
    @Override
    public JsonToken nextToken()
    {
        JsonToken t = super.nextToken();
        if (_lengthCheckingInput != null) {
            long consumed;
            try {
                consumed = _decodedLength();
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            if (consumed > 0L) {
                _streamReadConstraints.validateDocumentLength(consumed);
            }
        }
        return t;
    }

    // Exact decoding position (bytes decoded so far); only to be called if
    // `_lengthCheckingInput` is not null
    private long _decodedLength() throws IOException {
        long consumed = _lengthCheckingInput.bytesRead();
        if (_bufferingDecoder) {
            // NOTE: for a buffering decoder this is what remains in its buffer,
            //   undecoded; a direct decoder does not buffer, so raw count is exact
            consumed -= _decoder.inputStream().available();
        }
        // NOTE: for a direct decoder, raw count may include one byte read ahead by
        //   `checkInputEnd()` and pushed back ([dataformats-binary#797]). That byte
        //   is always part of the document, so it cannot cause false failures; it
        //   only means an over-limit error may be reported one token earlier
        //   (and within a value it has already been decoded, so count is exact)
        return consumed;
    }

    /**
     * Checks that a value of given length, about to be skipped, would not exceed
     * maximum document length: done up front so as not to skip (read) content
     * past the limit. Fixed-buffer input has its length validated up front by factory.
     */
    private void _validateValueLength(long len) throws IOException {
        if (_lengthCheckingInput != null) {
            long total = _decodedLength() + len;
            if (total < 0L) { // overflow for huge `len`
                total = Long.MAX_VALUE;
            }
            _streamReadConstraints.validateDocumentLength(total);
        }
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
        ApacheCodecRecycler recycler = _apacheCodecRecycler;
        if (recycler != null) {
            _apacheCodecRecycler = null;
            BinaryDecoder d = _decoder;
            if (d != null) {
                _decoder = null;
                recycler.release(d);
            }
            recycler.releaseToPool();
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
            _inputStream.close();
        }
    }

    /*
    /**********************************************************************
    /* Abstract method impls, text
    /**********************************************************************
     */
    
    // For now we do not store char[] representation...
    @Override
    public boolean hasStringCharacters() {
        return false;
    }

    @Override
    public String nextStringValue() throws JacksonException {
        return (nextToken() == JsonToken.VALUE_STRING) ? _textValue : null;
    }

    @Override
    public String getString() throws JacksonException
    {
        if (_currToken == JsonToken.VALUE_STRING) {
            return _textValue;
        }
        if (_currToken == JsonToken.PROPERTY_NAME) {
            return _avroContext.currentName();
        }
        if (_currToken != null) {
            // [dataformats-binary#845]: `_textValue` only set for String values
            if (_currToken.isNumeric()) {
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
                writer.write(_textValue);
            } catch (IOException e) {
                throw _wrapIOFailure(e);
            }
            return _textValue.length();
        }
        // [dataformats-binary#845]: only String values are held as-is;
        // others (numbers, names, markers) go via `getString()`
        return super.getString(writer);
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: general state
    /**********************************************************************
     */

    @Override
    public boolean checkInputEnd() throws IOException {
        if (_pushbackInput != null) {
            int b = _pushbackInput.read();
            if (b < 0) {
                return true;
            }
            _pushbackInput.unread(b);
            return false;
        }
        return _decoder.isEnd();
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext implementations: decoding
    /**********************************************************************
     */
    
    @Override
    public JsonToken decodeBoolean() throws IOException {
        return _decoder.readBoolean() ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE;
    }

    @Override
    public void skipBoolean() throws IOException {
        _decoder.skipFixed(1);
    }

    @Override
    public int decodeInt() throws IOException {
        return _decoder.readInt();
    }

    @Override
    public JsonToken decodeIntToken() throws IOException {
        _numberInt = _decoder.readInt();
        _numTypesValid = NR_INT;
        return JsonToken.VALUE_NUMBER_INT;
    }
    
    @Override
    public void skipInt() throws IOException {
        // ints use variable-length zigzagging; alas, no native skipping
        _decoder.readInt();
    }

    @Override
    public long decodeLong() throws IOException {
        return _decoder.readLong();
    }

    @Override
    public JsonToken decodeLongToken() throws IOException {
        _numberLong = _decoder.readLong();
        _numTypesValid = NR_LONG;
        return JsonToken.VALUE_NUMBER_INT;
    }

    @Override
    public void skipLong() throws IOException {
        // ints use variable-length zigzagging; alas, no native skipping
        _decoder.readLong();
    }

    @Override
    public JsonToken decodeFloat() throws IOException {
        _numberFloat = _decoder.readFloat();
        _numTypesValid = NR_FLOAT;
        return JsonToken.VALUE_NUMBER_FLOAT;
    }

    @Override
    public void skipFloat() throws IOException {
        // floats have fixed length of 4 bytes
        _decoder.skipFixed(4);
    }

    @Override
    public JsonToken decodeDouble() throws IOException {
        _numberDouble = _decoder.readDouble();
        _numTypesValid = NR_DOUBLE;
        return JsonToken.VALUE_NUMBER_FLOAT;
    }

    @Override
    public void skipDouble() throws IOException {
        // doubles have fixed length of 8 bytes
        _decoder.skipFixed(8);
    }

    @Override
    public void decodeString() throws IOException {
        _textValue = _readString();
    }

    /**
     * Helper method for reading a {@code string} value or Map key. Not done using
     * {@link BinaryDecoder#readString()}, which allocates a buffer for the full
     * declared length before reading any content (and keeps it as scratch buffer
     * of the decoder, which gets recycled). Instead, content that fits in the
     * (recyclable) input buffer is read into it; longer content is read using
     * {@link #_readBytes(int)}.
     *<p>
     * Value length is validated against {@link StreamReadConstraints#getMaxStringLength()}:
     * up front if even the shortest possible decoded {@code String} (one {@code char}
     * per 3 bytes of UTF-8) would be too long, and otherwise once decoded.
     */
    private String _readString() throws IOException
    {
        final int len = _decoder.readInt();
        if (len <= 0) {
            if (len < 0) {
                _reportError("Invalid length indicator for String: "+len);
            }
            return "";
        }
        _validateValueLength(len);
        // UTF-8 needs at most 3 bytes per `char`: anything longer is too long whatever
        // the content. Not via `validateStringLength()`, to report actual (byte) length
        final int maxLen = _streamReadConstraints.getMaxStringLength();
        if ((len / 3) > maxLen) {
            throw new StreamConstraintsException(String.format(
                    "String value length (%d bytes, so at least %d chars) exceeds the maximum allowed (%d, from `StreamReadConstraints.getMaxStringLength()`)",
                    len, len / 3, maxLen));
        }
        final String str;
        final byte[] buf = _scratchBuffer();
        if (len <= buf.length) {
            // this is simple raw read, safe to use:
            _decoder.readFixed(buf, 0, len);
            str = new String(buf, 0, len, StandardCharsets.UTF_8);
        } else {
            str = new String(_readBytes(len), StandardCharsets.UTF_8);
        }
        _streamReadConstraints.validateStringLength(str.length());
        return str;
    }

    /**
     * Accessor for the (recyclable) input buffer, used as scratch space: decoder
     * does its own buffering so the buffer is otherwise unused.
     */
    private byte[] _scratchBuffer() {
        byte[] buf = _inputBuffer;
        if (buf == null) { // `byte[]` input: no buffer allocated by constructor
            _inputBuffer = buf = _ioContext.allocReadIOBuffer();
            _bufferRecyclable = true; // so that it gets released on close
        }
        return buf;
    }

    @Override
    public JsonToken decodeStringToken() throws IOException {
        decodeString();
        return JsonToken.VALUE_STRING;
    }
    
    @Override
    public void skipString() throws IOException {
        // Not delegated to `BinaryDecoder.skipString()`: it does not check sign of length
        long len = _decoder.readLong();
        if (len < 0L) {
            _reportError("Invalid length indicator for String: "+len);
        }
        _validateValueLength(len);
        _skipBytes(len);
    }

    @Override
    public JsonToken decodeBytes() throws IOException {
        int len = _decoder.readInt();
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
     * the full result buffer up front only if length is modest (at most
     * {@code LONGEST_NON_CHUNKED_BINARY_READ}); otherwise reads content in chunks,
     * so that truncated content is reported before a buffer of the declared
     * length is allocated. Declared length is never trusted for larger values
     * (decoder does not expose how much content is actually buffered).
     *
     * @since 2.18.12
     */
    private byte[] _readBytes(final int len) throws IOException
    {
        if (len <= LONGEST_NON_CHUNKED_BINARY_READ) {
            byte[] b = new byte[len];
            // this is simple raw read, safe to use:
            _decoder.readFixed(b, 0, len);
            return b;
        }
        // Reuse input buffer as scratch space instead of allocating a chunk-sized array
        final byte[] chunk = _scratchBuffer();
        final ByteArrayBuilder bb = _getByteArrayBuilder();
        int left = len;
        while (left > 0) {
            int count = Math.min(chunk.length, left);
            _decoder.readFixed(chunk, 0, count);
            bb.write(chunk, 0, count);
            left -= count;
        }
        return bb.toByteArray();
    }

    @Override
    public void skipBytes() throws IOException {
        // Not delegated to `BinaryDecoder.skipBytes()`: it does not check sign of length
        long len = _decoder.readLong();
        if (len < 0L) {
            _reportError("Invalid length indicator for Bytes: "+len);
        }
        _validateValueLength(len);
        _skipBytes(len);
    }

    @Override
    public JsonToken decodeFixed(int size) throws IOException {
        _binaryValue = _readBytes(size);
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    @Override
    public void skipFixed(int size) throws IOException {
        _decoder.skipFixed(size);
    }

    // // // Array decoding

    @Override
    public long decodeArrayStart() throws IOException {
        return _decoder.readArrayStart();
    }

    @Override
    public long decodeArrayNext() throws IOException {
        return _decoder.arrayNext();
    }

    @Override
    public long skipArray() throws IOException {
        return _skipChunkElements(false);
    }

    // // // Map decoding
    
    @Override
    public String decodeMapKey() throws IOException {
        return _readString();
    }

    @Override
    public long decodeMapStart() throws IOException {
        return _decoder.readMapStart();
    }

    @Override
    public long decodeMapNext() throws IOException {
        return _decoder.mapNext();
    }

    @Override
    public long skipMap() throws IOException {
        return _skipChunkElements(true);
    }

    // Used for skipping Arrays and Maps, instead of `BinaryDecoder.skipArray()`/`skipMap()`
    // which do not check the sign of block byte size: a negative size would move
    // decoder position backwards (possibly causing an infinite loop)
    private long _skipChunkElements(boolean isMap) throws IOException {
        long result = _decoder.readLong();
        while (result < 0L) {
            if (result == Long.MIN_VALUE) { // cannot be negated into valid count
                _reportError("Invalid item count for Array/Map block: "+result);
            }
            long bytecount = _decoder.readLong();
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
            _skipBytes(bytecount);
            result = _decoder.readLong();
        }
        return result;
    }

    // Caller must verify that `len` is not negative
    private void _skipBytes(long len) throws IOException {
        while (len > Integer.MAX_VALUE) {
            _decoder.skipFixed(Integer.MAX_VALUE);
            len -= Integer.MAX_VALUE;
        }
        if (len > 0L) {
            _decoder.skipFixed((int) len);
        }
    }
    
    // // // Misc other decoding
    
    @Override
    public int decodeIndex() throws IOException {
        return (_branchIndex = _decoder.readIndex());
    }

    @Override
    public int decodeEnum() throws IOException {
        return (_enumIndex = _decoder.readEnum());
    }

    /*
    /**********************************************************************
    /* Methods for AvroReadContext impls, other
    /**********************************************************************
     */

    @Override
    protected JsonToken setString(String str) {
        _textValue = str;
        return JsonToken.VALUE_STRING;
    }

    /*
    /**********************************************************
    /* Helper classes
    /**********************************************************
     */

    /**
     * {@link InputStream} wrapper that applies {@link StreamReadConstraints#validateDocumentLength}
     * to the number of bytes read so far, for use with Apache {@link BinaryDecoder} which
     * reads from the stream directly.
     *<p>
     * Note that a buffering {@link BinaryDecoder} pulls content from the stream ahead of
     * the actual decoding position, by up to its buffer size: bytes that have been read
     * but not (yet) decoded must not count towards document length, or a caller could be
     * failed for content it never decoded. So this check allows the buffer size as slack,
     * which makes it a backstop -- it bounds how much can be pulled while decoding a single
     * value -- rather than the primary check. The exact decoding position is applied at
     * every token boundary instead, by {@link ApacheAvroParserImpl#nextToken()}
     * [dataformats-binary#806].
     *
     * @since 3.1.7
     */
    private final static class LengthCheckingInputStream extends FilterInputStream
    {
        private final StreamReadConstraints _constraints;

        /**
         * Maximum number of bytes decoder may have read but not yet decoded.
         */
        private final int _readAheadSlack;

        private long _bytesRead;

        LengthCheckingInputStream(InputStream in, StreamReadConstraints constraints,
                int readAheadSlack) {
            super(in);
            _constraints = constraints;
            _readAheadSlack = readAheadSlack;
        }

        public long bytesRead() { return _bytesRead; }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                ++_bytesRead;
                _validateLength();
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int count = in.read(b, off, len);
            if (count > 0) {
                _bytesRead += count;
                _validateLength();
            }
            return count;
        }

        @Override
        public long skip(long n) throws IOException {
            long count = in.skip(n);
            if (count > 0) {
                _bytesRead += count;
                _validateLength();
            }
            return count;
        }

        private void _validateLength() throws IOException {
            // [dataformats-binary#806]: trip point is unchanged -- read-ahead is still
            //   allowed as slack -- but what gets reported is the real count of bytes
            //   pulled, not that count less the slack, which is not a document length
            final long maxLen = _constraints.getMaxDocumentLength();
            if ((maxLen > 0L) && ((_bytesRead - _readAheadSlack) > maxLen)) {
                _constraints.validateDocumentLength(_bytesRead);
            }
        }
    }
}
