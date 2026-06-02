package com.filetransfer.core;

import java.io.IOException;

public interface TransportChannel {
    void send(Chunk chunk) throws IOException;
    Chunk receive() throws IOException;
    void close() throws IOException;
}
