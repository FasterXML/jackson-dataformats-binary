package tools.jackson.dataformat.avro.ser;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.apache.avro.Schema;
import org.apache.avro.file.DataFileWriter;
import org.apache.avro.generic.GenericArray;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DatumWriter;

import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.dataformat.avro.AvroGenerator;
import tools.jackson.dataformat.avro.AvroWriteFeature;

class RootContext
    extends AvroWriteContext
{
    protected final BinaryEncoder _encoder;

    /**
     * We need to keep reference to the root value here; either
     * <code>GenericContainer</code> or <code>Map</code> (yes,
     * Avro APIs are... odd).
     */
    protected Object _rootValue;

    /**
     * Lazily created instance for encoding: reused in case of root value sequences.
     */
    private NonBSGenericDatumWriter<Object> _writer;

    private byte[] _singleObjectHeader;

    public RootContext(AvroGenerator generator, Schema schema, BinaryEncoder encoder) {
        super(TYPE_ROOT, null, generator, schema, null);
        _encoder = encoder;
    }

    @Override
    public Object rawValue() { return _rootValue; }

    @Override
    public final AvroWriteContext createChildArrayContext(Object currValue) {
        // verify that root type is array (or compatible)
        switch (_schema.getType()) {
        case ARRAY:
        case UNION: // maybe
            break;
        default:
            throw new IllegalStateException("Can not write START_ARRAY; schema type is "
                    +_schema.getType());
        }
        GenericArray<Object> arr = _createArray(_schema);
        _rootValue = arr;
        return new ArrayWriteContext(this, _generator, arr, currValue);
    }

    @Override
    public final AvroWriteContext createChildObjectContext(Object currValue) {
        // verify that root type is record (or compatible)
        switch (_schema.getType()) {
        case RECORD:
            {
                GenericRecord rec = _createRecord(_schema, currValue);
                _rootValue = rec;
                return new ObjectWriteContext(this, _generator, rec, currValue);
            }
        case UNION: // maybe: may resolve to either Record or Map
            {
                AvroWriteContext child = _createObjectContext(_schema, currValue);
                _rootValue = child.rawValue();
                return child;
            }
        case MAP: // used to not be supported
            {
                MapWriteContext ctxt = new MapWriteContext(this, _generator, _schema, currValue);
                _rootValue = ctxt.rawValue();
                return ctxt;
            }
        default:
        }
        throw new IllegalStateException("Can not write START_OBJECT; schema type is "
                +_schema.getType());
    }

    @Override
    public void writeValue(Object value) throws IOException {
        if (_generator.isEnabled(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING)) {
            _writeSingleObject(value);
        } else {
            _writer().write(value, _encoder);
        }
    }

    @Override
    public void writeString(String value) throws IOException {
        writeValue(value);
    }

    @Override
    public void writeNull() throws IOException {
        writeValue(null);
    }

    private void _writeSingleObject(Object value) throws IOException {
        if (_generator.isEnabled(AvroWriteFeature.AVRO_FILE_OUTPUT)) {
            throw new StreamWriteException(_generator,
                    "WRITE_SINGLE_OBJECT_ENCODING cannot be combined with AVRO_FILE_OUTPUT");
        }
        if (_singleObjectHeader == null) {
            _singleObjectHeader = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                    .put((byte) 0xC3).put((byte) 0x01)
                    .putLong(_generator.getSchema().getWriterFingerprint()).array();
        }
        _encoder.writeFixed(_singleObjectHeader);
        _writer().write(value, _encoder);
    }

    @SuppressWarnings("resource")
    @Override
    public void complete() throws IOException {
        final Object rootValue = _rootValue;
        _rootValue = null;

        if (_generator.isEnabled(AvroWriteFeature.WRITE_SINGLE_OBJECT_ENCODING)) {
            if (rootValue != null) {
                _writeSingleObject(rootValue);
            }
            return;
        }
        if (_generator.isEnabled(AvroWriteFeature.AVRO_FILE_OUTPUT)) {
            if (_encoder.bytesBuffered() > 0) {
                _encoder.flush();
            }
            OutputStream outputStream = (OutputStream) _generator.streamWriteOutputTarget();
            DatumWriter<Object> datumWriter = new NonBSGenericDatumWriter<>(_schema);
            DataFileWriter<Object> dataFileWriter = new DataFileWriter<>(datumWriter);

            dataFileWriter.create(_schema, outputStream);
            dataFileWriter.append(rootValue);
            dataFileWriter.close();
            return;
        }
        if (rootValue != null) {
            _writer().write(rootValue, _encoder);
        }
        _encoder.flush();
    }

    @Override
    public void appendDesc(StringBuilder sb) {
        sb.append("/");
    }

    protected void _reportError() {
        throw new IllegalStateException("Can not write values directly in root context, outside of Records/Arrays");
    }

    private final NonBSGenericDatumWriter<Object> _writer() {
        NonBSGenericDatumWriter<Object> w = _writer;
        if (w == null){
            w = new NonBSGenericDatumWriter<>(_schema);
            _writer = w;
        }
        return w;
    }
}
