package cs1302.tracer.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Reads the CLI's {@code --stdin-file} as strict UTF-8 and names the reason when it cannot. A UTF-8 byte-order mark
 * is kept, as {@code java Main < file} keeps it.
 */
final class GuestInputFile {

    /** Prevents instantiation. */
    private GuestInputFile() {} // GuestInputFile

    /**
     * Reads a guest-input file.
     *
     * @param path File named by {@code --stdin-file}, as the caller gave it.
     * @return Decoded file content.
     * @throws Unreadable If the file cannot be read or is not valid UTF-8.
     */
    static String read(Path path) throws Unreadable {
        return read(path, Files::readAllBytes);
    } // read

    /**
     * Reads a guest-input file through a byte source.
     *
     * @param path File named by {@code --stdin-file}, as the caller gave it.
     * @param reader Byte source for {@code path}.
     * @return Decoded file content.
     * @throws Unreadable If the file cannot be read or is not valid UTF-8.
     */
    static String read(Path path, ByteReader reader) throws Unreadable {
        byte[] bytes;
        try {
            bytes = reader.read(path);
        } catch (NoSuchFileException missing) {
            throw new Unreadable(path, "no such file");
        } catch (IOException failure) {
            // A directory fails with "Is a directory" on Unix and AccessDeniedException on Windows.
            throw new Unreadable(path, Files.isDirectory(path) ? "not a regular file"
                    : failure instanceof AccessDeniedException ? "access denied"
                    : Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()));
        } // try
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        // UTF-8 never decodes to more chars than it has bytes, so one pass cannot overflow.
        CharBuffer out = CharBuffer.allocate(bytes.length);
        if (decoder.decode(in, out, true).isError()) {
            throw new Unreadable(path, "not valid UTF-8 at byte offset " + in.position());
        } // if
        return out.flip().toString();
    } // read

    /** Supplies a file's bytes; tests substitute read failures that a file system cannot produce on demand. */
    @FunctionalInterface
    interface ByteReader {

        /**
         * Reads all bytes of a file.
         *
         * @param path File to read.
         * @return File content.
         * @throws IOException If the file cannot be read.
         */
        byte[] read(Path path) throws IOException;

    } // ByteReader

    /** A guest-input file that cannot be read; its message names the file and the reason. */
    static final class Unreadable extends IOException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the failure.
         *
         * @param path File named by {@code --stdin-file}.
         * @param reason Why it cannot be used.
         */
        Unreadable(Path path, String reason) {
            super("cannot read --stdin-file " + path + ": " + reason);
        } // Unreadable

        /**
         * Returns the message alone, which becomes the envelope diagnostic.
         *
         * @return The message.
         */
        @Override
        public String toString() {
            return getMessage();
        } // toString

    } // Unreadable

} // GuestInputFile
