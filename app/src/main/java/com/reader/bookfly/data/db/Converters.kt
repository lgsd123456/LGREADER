package com.reader.bookfly.data.db

import androidx.room.TypeConverter
import com.reader.bookfly.data.model.BookFormat

class Converters {
    @TypeConverter
    fun fromBookFormat(format: BookFormat): String = format.name

    @TypeConverter
    fun toBookFormat(value: String): BookFormat = BookFormat.valueOf(value)
}
