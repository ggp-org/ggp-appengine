package org.ggp.cloud.datastore;

import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Blob;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.DatastoreOptions;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.ListValue;
import com.google.cloud.datastore.Value;
import com.google.cloud.datastore.ValueType;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Factory and safe legacy-JDO property readers for Google Cloud Datastore.
 */
public final class DatastoreClients {
    private DatastoreClients() {}

    /**
     * Builds a Datastore client using {@code DATASTORE_EMULATOR_HOST} when set,
     * otherwise Application Default Credentials (optionally scoped to {@code GOOGLE_CLOUD_PROJECT}).
     */
    public static Datastore createDefault() {
        DatastoreOptions.Builder builder = DatastoreOptions.newBuilder()
            .setTransportOptions(DatastoreOptions.getDefaultHttpTransportOptions());
        String projectId = System.getenv("GOOGLE_CLOUD_PROJECT");
        if (projectId != null && !projectId.isBlank()) {
            builder.setProjectId(projectId.trim());
        }
        String emulatorHost = System.getenv("DATASTORE_EMULATOR_HOST");
        if (emulatorHost != null && !emulatorHost.isBlank()) {
            builder.setHost(emulatorHost.trim().startsWith("http")
                ? emulatorHost.trim()
                : "http://" + emulatorHost.trim());
        }
        return builder.build().getService();
    }

    public static Optional<String> getString(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Optional.empty();
        }
        Value<?> value = entity.getValue(property);
        if (value.getType() == ValueType.STRING) {
            return Optional.of(entity.getString(property));
        }
        if (value.getType() == ValueType.BLOB) {
            // Some legacy DataNucleus/JDO Text fields may appear as blobs in exports
            return Optional.of(new String(entity.getBlob(property).toByteArray(), StandardCharsets.UTF_8));
        }
        return Optional.empty();
    }

    public static String getStringOrDefault(Entity entity, String property, String defaultValue) {
        return getString(entity, property).orElse(defaultValue);
    }

    public static Optional<Long> getLong(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Optional.empty();
        }
        Value<?> value = entity.getValue(property);
        return switch (value.getType()) {
            case LONG -> Optional.of(entity.getLong(property));
            case DOUBLE -> Optional.of((long) entity.getDouble(property));
            default -> Optional.empty();
        };
    }

    public static long getLongOrDefault(Entity entity, String property, long defaultValue) {
        return getLong(entity, property).orElse(defaultValue);
    }

    public static Optional<Boolean> getBoolean(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Optional.empty();
        }
        if (entity.getValue(property).getType() == ValueType.BOOLEAN) {
            return Optional.of(entity.getBoolean(property));
        }
        return Optional.empty();
    }

    public static boolean getBooleanOrDefault(Entity entity, String property, boolean defaultValue) {
        return getBoolean(entity, property).orElse(defaultValue);
    }

    public static Optional<Instant> getInstant(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Optional.empty();
        }
        Value<?> value = entity.getValue(property);
        if (value.getType() == ValueType.TIMESTAMP) {
            Timestamp ts = entity.getTimestamp(property);
            return Optional.of(Instant.ofEpochSecond(ts.getSeconds(), ts.getNanos()));
        }
        if (value.getType() == ValueType.LONG) {
            return Optional.of(Instant.ofEpochMilli(entity.getLong(property)));
        }
        return Optional.empty();
    }

    public static Optional<Date> getDate(Entity entity, String property) {
        return getInstant(entity, property).map(Date::from);
    }

    public static Optional<byte[]> getBytes(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Optional.empty();
        }
        if (entity.getValue(property).getType() == ValueType.BLOB) {
            Blob blob = entity.getBlob(property);
            return Optional.of(blob.toByteArray());
        }
        return Optional.empty();
    }

    public static List<String> getStringList(Entity entity, String property) {
        if (entity == null || !entity.contains(property) || entity.isNull(property)) {
            return Collections.emptyList();
        }
        Value<?> value = entity.getValue(property);
        if (value.getType() == ValueType.LIST) {
            List<? extends Value<?>> items = ((ListValue) value).get();
            List<String> result = new ArrayList<>(items.size());
            for (Value<?> item : items) {
                if (item.getType() == ValueType.STRING) {
                    result.add((String) item.get());
                }
            }
            return result;
        }
        if (value.getType() == ValueType.STRING) {
            return List.of(entity.getString(property));
        }
        return Collections.emptyList();
    }
}
