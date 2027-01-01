/*
 * Copyright © 2024-2026 Lolaf.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.lolaf.staffix.jdbc.ddl.entity.components;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serializable;
import java.time.Instant;

/**
 * The {@code fix_components} row: one component's settings, held by one store of one engine.
 */
@Entity
@Table(name = "fix_components")
@Getter
@Setter
public class FixComponentRow {

    @EmbeddedId
    private FixComponentRowId id;

    /**
     * The settings document as JSON, of the same column type as that of a session's settings.
     */
    @JdbcTypeCode(SqlTypes.LONG32VARCHAR)
    @Column(name = "settings", nullable = false)
    private String settings;

    /**
     * Incremented by every write and checked by it, so two writers cannot overwrite each other unseen.
     */
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Embeddable
    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class FixComponentRowId implements Serializable {

        @Column(name = "engine_id", nullable = false, length = 255)
        private String engineId;

        @Column(name = "store_instance_id", nullable = false, length = 255)
        private String instanceId;

        // Hibernate orders key columns by property name: this one sorts last, so the key starts with the engine and the
        // store, which every query of the store filters on. One column for the kind, the type and the id, as MySQL
        // refuses a key of more than three columns of this length
        @Column(name = "component", nullable = false, length = 255)
        private String qualifiedName;
    }
}
