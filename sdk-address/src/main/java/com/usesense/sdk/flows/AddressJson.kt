package com.usesense.sdk.flows

/** The strings of a JSON array, as the core's run models read them; empty for null. */
internal fun org.json.JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) out.add(optString(i))
    return out
}
