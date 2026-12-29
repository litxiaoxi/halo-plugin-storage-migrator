package cn.litx.storagemigrator.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import run.halo.app.extension.Unstructured;

/**
 * JSON mapping helpers built on Halo's extension ObjectMapper
 * ({@link Unstructured#OBJECT_MAPPER}), which preserves persisted field
 * semantics such as numeric {@code metadata.version} and uses string enum
 * values with non-null inclusion.
 */
public final class HaloJson {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private HaloJson() {
    }

    /** Halo extension mapper (Jackson 2), a copy of {@code JsonUtils.mapper()}. */
    public static ObjectMapper mapper() {
        return Unstructured.OBJECT_MAPPER;
    }

    public static Map<String, Object> toMap(Object value) {
        if (value == null) {
            return null;
        }
        Map<String, Object> result = mapper().convertValue(value, MAP_TYPE);
        return result;
    }

    public static <T> T fromMap(Map<String, ?> map, Class<T> type) {
        if (map == null) {
            return null;
        }
        return mapper().convertValue(map, type);
    }

    @SuppressWarnings("unchecked")
    public static <T> T fromUnstructured(Unstructured record, Class<T> type) {
        if (record == null) {
            return null;
        }
        Map<String, Object> data = record.getData();
        return fromMap(data, type);
    }

    public static Unstructured toUnstructured(Object value) {
        return new Unstructured(toMap(value));
    }

    public static String toJson(Object value) {
        try {
            return mapper().writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("Unable to serialize JSON", error);
        }
    }

    public static JsonNode readTree(String json) {
        try {
            return mapper().readTree(json);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("Unable to parse JSON", error);
        }
    }

    public static Map<String, Object> deepCopy(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        Map<String, Object> copy = mapper().convertValue(map, MAP_TYPE);
        return copy;
    }

    public static Map<String, Object> mutableCopy(Map<String, ?> map) {
        if (map == null) {
            return new LinkedHashMap<>();
        }
        return new LinkedHashMap<>(map);
    }
}
