package cs1302.tracer.internal;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Reads the CLI's {@code --stdin-file} as strict UTF-8 and names the reason when it cannot. A UTF-8 byte-order mark
 * is kept, as {@code java Main < file} keeps it.
 */
final class GuestInputFile {

    /** Characters decoded per validation step; bounds the scratch buffer independently of the file size. */
    private static final int CHUNK = 8192;

    /** Prevents instantiation. */
    private GuestInputFile() {} // GuestInputFile

    /**
     * Reads a guest-input file.
     *
     * @param file File named by {@code --stdin-file}, as the caller gave it.
     * @return Decoded file content.
     * @throws Unreadable If the name is not a valid path, or the file cannot be read or is not valid UTF-8.
     */
    static String read(File file) throws Unreadable {
        Path path;
        try {
            path = file.toPath();
        } catch (InvalidPathException invalid) {
            // For example "in?.txt" on Windows, or a name containing NUL anywhere.
            throw new Unreadable(file.toString(), invalid.getReason());
        } // try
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
            throw new Unreadable(path.toString(), "no such file");
        } catch (IOException failure) {
            throw new Unreadable(path.toString(), reason(path, failure));
        } // try
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        // Validate through a fixed scratch buffer, then decode once into the String, so peak memory stays close to
        // the file plus its String, as with Files.readString.
        CharBuffer scratch = CharBuffer.allocate(CHUNK);
        CoderResult result = decoder.decode(in, scratch, true);
        while (result.isOverflow()) {
            scratch.clear();
            result = decoder.decode(in, scratch, true);
        } // while
        if (result.isError()) {
            throw new Unreadable(path.toString(), "not valid UTF-8 at byte offset " + in.position());
        } // if
        return new String(bytes, StandardCharsets.UTF_8);
    } // read

    /**
     * Names why a file other than a missing one could not be read.
     *
     * @param path File that failed.
     * @param failure Read failure.
     * @return Reason without the file name.
     */
    private static String reason(Path path, IOException failure) {
        // A directory fails with "Is a directory" on Unix and AccessDeniedException on Windows.
        if (Files.isDirectory(path)) {
            return "not a regular file";
        } // if
        if (failure instanceof AccessDeniedException) {
            return "access denied";
        } // if
        if (failure instanceof FileSystemException system && system.getReason() != null) {
            // getMessage() would repeat the file name, for example "notes.txt/x: Not a directory".
            return system.getReason();
        } // if
        return Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
    } // reason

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
         * @param file File named by {@code --stdin-file}.
         * @param reason Why it cannot be used.
         */
        Unreadable(String file, String reason) {
            super("cannot read --stdin-file " + file + ": " + reason);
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
