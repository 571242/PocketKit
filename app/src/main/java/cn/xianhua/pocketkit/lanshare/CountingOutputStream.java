package cn.xianhua.pocketkit.lanshare;

import java.io.IOException;
import java.io.OutputStream;

/**
 * 轻量字节计数输出流：直接包装底层 {@link OutputStream}，精确统计已写入的字节数。
 *
 * 不继承 {@code FilterOutputStream}，避免默认的 {@code write(byte[], int, int)} 逐字节循环转发。
 */
final class CountingOutputStream extends OutputStream {

    private final OutputStream delegate;
    private long written;

    CountingOutputStream(OutputStream delegate) {
        this.delegate = delegate;
    }

    long bytesWritten() {
        return written;
    }

    @Override public void write(int b) throws IOException {
        delegate.write(b);
        written++;
    }

    @Override public void write(byte[] b) throws IOException {
        write(b, 0, b.length);
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        delegate.write(b, off, len);
        written += len;
    }

    @Override public void flush() throws IOException {
        delegate.flush();
    }

    @Override public void close() throws IOException {
        delegate.close();
    }
}
