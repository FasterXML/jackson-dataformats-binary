package com.fasterxml.jackson.dataformat.cbor.parse;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;

import static org.junit.jupiter.api.Assertions.assertThrows;

public class IncompleteTag944Test
{
    @Test
    public void testTagWithoutContent() throws Exception
    {
        ObjectMapper mapper = new ObjectMapper(new CBORFactory());
        byte[] input = { (byte) 0xC0 };

        assertThrows(StreamReadException.class,
                () -> mapper.readTree(input));
    }
    @Test
    public void testMultipleTagsWithoutContent() throws Exception
    {
        ObjectMapper mapper = new ObjectMapper(new CBORFactory());
        byte[] input = { (byte) 0xC0, (byte) 0xC1 };

        assertThrows(StreamReadException.class,
                () -> mapper.readTree(input));
    }

    @Test
    public void testTagFromInputStream() throws Exception
    {
        ObjectMapper mapper = new ObjectMapper(new CBORFactory());
        byte[] input = { (byte) 0xC0 };

        assertThrows(StreamReadException.class,
                () -> mapper.readTree(new java.io.ByteArrayInputStream(input)));
    }
}