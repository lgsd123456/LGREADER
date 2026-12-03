package com.reader.bookfly.reader.engine

/**
 * JNI bridge to libmobi for MOBI/AZW3 parsing.
 */
object MobiNative {
    init {
        System.loadLibrary("bookfly_mobi")
    }

    /**
     * Extract MOBI/AZW3 content to a directory.
     * Writes HTML, CSS, and image files.
     * @return number of HTML files extracted, or negative on error
     */
    external fun extractToDir(inputPath: String, outputDir: String): Int

    /**
     * Get metadata from a MOBI file.
     * @return array of [title, author]
     */
    external fun getMetadata(inputPath: String): Array<String>
}
