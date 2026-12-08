package cs1302.tracer.internal.batch;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * Deserializes a JSON array of strings without coercing numbers or booleans into strings.
 * Null elements are preserved so request validation can reject them while retaining the job correlation ID.
 */
final class StrictStringListAdapter implements JsonDeserializer<List<String>> {

    /** Creates a stateless JSON adapter. */
    StrictStringListAdapter() {} // StrictStringListAdapter

    @Override
    public List<String> deserialize(JsonElement json, Type type, JsonDeserializationContext context) {
        if (!json.isJsonArray()) {
            throw new JsonParseException("args must be an array of strings");
        } // if
        List<String> values = new ArrayList<>();
        for (JsonElement element : json.getAsJsonArray()) {
            if (element.isJsonNull()) {
                values.add(null);
                continue;
            } // if
            if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
                values.add(element.getAsString());
                continue;
            } // if
            throw new JsonParseException("args entries must be strings");
        } // for
        return values;
    } // deserialize

} // StrictStringListAdapter
