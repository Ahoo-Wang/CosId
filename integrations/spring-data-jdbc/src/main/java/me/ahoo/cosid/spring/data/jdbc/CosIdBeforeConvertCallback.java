/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


package me.ahoo.cosid.spring.data.jdbc;

import me.ahoo.cosid.IntIdGenerator;
import me.ahoo.cosid.accessor.CosId;
import me.ahoo.cosid.accessor.IdFiller;
import me.ahoo.cosid.runtime.CosIdRuntime;
import me.ahoo.cosid.time.UuidV7Generator;

import org.springframework.data.mapping.PersistentEntity;
import org.springframework.data.mapping.PersistentPropertyAccessor;
import org.springframework.data.relational.core.mapping.RelationalMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.mapping.event.BeforeConvertCallback;

import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;

/**
 * Fills the ids of a Spring Data JDBC aggregate before it is converted for an insert: its
 * {@link CosId} fields through the runtime's {@link IdFiller}, then its {@code @Id} property, when still unset, from
 * the {@code @CosId} generator on that property or the {@code idGenerator} (as 4.x did with the shared generator). The
 * {@code @Id} goes through Spring Data's property accessor, so an immutable aggregate (a record, a wither) comes back
 * as a new instance — including when {@code @Id} carries {@code @CosId}.
 *
 * <p>An unset id is {@code null}, a number {@code <= 0} or an empty string; {@code long}, {@code int}, {@code String}
 * and {@code UUID} (from a {@link UuidV7Generator}) ids are supported, other id types are left to the application.
 */
public class CosIdBeforeConvertCallback implements BeforeConvertCallback<Object> {
    /** The generator of {@code @Id} properties by default. */
    public static final String DEFAULT_ID_GENERATOR = "default";

    private final CosIdRuntime runtime;
    private final RelationalMappingContext mappingContext;
    private final String idGenerator;

    /**
     * A callback that fills {@code @Id} properties from the {@code default} generator.
     *
     * @param runtime        the runtime
     * @param mappingContext the mapping context of the aggregates
     */
    public CosIdBeforeConvertCallback(CosIdRuntime runtime, RelationalMappingContext mappingContext) {
        this(runtime, mappingContext, DEFAULT_ID_GENERATOR);
    }

    /**
     * A callback.
     *
     * @param runtime        the runtime
     * @param mappingContext the mapping context of the aggregates
     * @param idGenerator    the generator of {@code @Id} properties
     */
    public CosIdBeforeConvertCallback(CosIdRuntime runtime, RelationalMappingContext mappingContext, String idGenerator) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.mappingContext = Objects.requireNonNull(mappingContext, "mappingContext");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    }

    @Override
    public Object onBeforeConvert(Object aggregate) {
        PersistentEntity<?, RelationalPersistentProperty> entity = mappingContext.getRequiredPersistentEntity(aggregate.getClass());
        RelationalPersistentProperty id = entity.getIdProperty();
        String cosIdGenerator = id == null ? null : cosIdGenerator(entity, id);
        if (cosIdGenerator == null) {
            runtime.filler().fill(aggregate);
        }
        if (id == null) {
            return aggregate;
        }
        PersistentPropertyAccessor<Object> accessor = entity.getPropertyAccessor(aggregate);
        if (!isUnset(accessor.getProperty(id))) {
            return aggregate;
        }
        String generatorName = cosIdGenerator != null ? cosIdGenerator : idGenerator;
        Class<?> type = id.getType();
        Object value;
        if (type == long.class || type == Long.class) {
            value = runtime.generator(generatorName).generate();
        } else if (type == int.class || type == Integer.class) {
            value = runtime.get(generatorName, IntIdGenerator.class).generate();
        } else if (type == String.class) {
            value = runtime.text(generatorName).get();
        } else if (type == UUID.class) {
            value = nextUuid(generatorName);
        } else if (cosIdGenerator != null) {
            throw new IllegalStateException("@CosId @Id property " + entity.getType().getName() + '.' + id.getName() + " is a "
                + type.getName() + ": only long, Long, int, Integer, String and UUID are supported");
        } else {
            return aggregate;
        }
        accessor.setProperty(id, value);
        return accessor.getBean();
    }

    private UUID nextUuid(String generatorName) {
        try {
            return runtime.get(generatorName, UuidV7Generator.class).generateUuid();
        } catch (NoSuchElementException e) {
            if (runtime.describe().containsKey(generatorName)) {
                throw new IllegalStateException("Generator [" + generatorName + "] is not a UuidV7Generator and cannot fill a UUID @Id field", e);
            }
            throw e;
        }
    }

    private static String cosIdGenerator(PersistentEntity<?, RelationalPersistentProperty> entity, RelationalPersistentProperty id) {
        CosId onProperty = id.findAnnotation(CosId.class);
        if (onProperty != null) {
            return onProperty.value();
        }
        for (Class<?> c = entity.getType(); c != null && c != Object.class; c = c.getSuperclass()) {
            CosId onType = c.getDeclaredAnnotation(CosId.class);
            if (onType != null && onType.field().equals(id.getName())) {
                return onType.value();
            }
        }
        return null;
    }

    private static boolean isUnset(Object value) {
        return switch (value) {
            case null -> true;
            case Number number -> number.longValue() <= 0;
            case String text -> text.isEmpty();
            default -> false;
        };
    }
}
