package me.mallows.komado.protocol

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

internal fun readFixture(name: String): JsonObject =
    File(System.getProperty("komado.fixtures"), name).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
