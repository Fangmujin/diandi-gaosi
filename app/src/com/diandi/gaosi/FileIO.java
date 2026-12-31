package com.diandi.gaosi;

import java.io.*;

/** File helpers compatible with Android 7 (java.nio.file requires API 26). */
final class FileIO {
    private FileIO() {}
    static byte[] read(File file) throws IOException {
        try (RandomAccessFile source = new RandomAccessFile(file,"r")) {
            long length = source.length();
            if (length > Integer.MAX_VALUE) throw new IOException("file too large");
            byte[] data = new byte[(int)length];
            source.readFully(data);
            return data;
        }
    }
    static void write(File file, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }
}
