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
package org.lolaf.staffix.impl;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What uses the engine's components now, which the settings of the sessions do not tell: a live session keeps the
 * components of its old settings until it moves to the new ones, and a follower those it opened a store with.
 * Components are compared by identity, as one may equal the one replacing it.
 */
public final class ComponentUsageTracker {

    private final Set<Hold> holds;
    private final List<WeakReference<Object>> retired;
    private final Map<Object, Runnable> onceUnused;

    ComponentUsageTracker() {
        this.holds = new HashSet<>();
        this.retired = new ArrayList<>();
        this.onceUnused = new IdentityHashMap<>();
    }

    /**
     * @param user       what to call the user in an error
     * @param components the components it uses between {@link Hold#acquire} and {@link Hold#release}
     */
    Hold newHold(String user, List<Object> components) {
        return new Hold(this, user, components);
    }

    /**
     * Refuses any new use of a component, unless something uses it now.
     *
     * @return the users that prevent it, empty once the component is retired
     */
    synchronized List<String> retire(Object component) {
        List<String> users = usersOf(component);
        if (users.isEmpty()) {
            retired.removeIf(old -> old.get() == null);
            retired.add(new WeakReference<>(component));
        }
        return users;
    }

    synchronized List<String> usersOf(Object component) {
        return holds.stream()
                .filter(hold -> hold.components.stream().anyMatch(held -> held == component))
                .map(hold -> hold.user)
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    synchronized void cancelRetirement(Object component) {
        retired.removeIf(old -> old.get() == component);
    }

    private boolean isRetired(Object component) {
        return retired.stream().anyMatch(old -> old.get() == component);
    }

    /**
     * Retires a component once nothing uses it.
     *
     * @param action run then, at once when nothing uses it now, else by the thread ending its last use
     */
    void retireOnceUnused(Object component, Runnable action) {
        synchronized (this) {
            if (!retire(component).isEmpty()) {
                onceUnused.put(component, action);
                return;
            }
        }
        action.run();
    }

    private synchronized List<Runnable> remove(Hold hold) {
        holds.remove(hold);
        return hold.components.stream()
                .filter(onceUnused::containsKey)
                .filter(component -> retire(component).isEmpty())
                .map(onceUnused::remove)
                .collect(Collectors.toList());
    }

    private synchronized void acquire(Hold hold) {
        if (hold.components.stream().anyMatch(this::isRetired)) {
            throw new IllegalStateException(hold.user + " uses a component that was just removed from the engine");
        }
        holds.add(hold);
    }

    private void release(Hold hold) {
        remove(hold).forEach(Runnable::run);
    }

    /**
     * What one session, or one store of a follower, has on the components it runs on: it prevents their removal.
     */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Hold {

        private final ComponentUsageTracker tracker;
        private final String user;
        private final List<Object> components;

        /**
         * @throws IllegalStateException if one of the components was removed since it was looked up
         */
        public void acquire() {
            tracker.acquire(this);
        }

        /**
         * Does nothing when it is not acquired, or already released.
         */
        public void release() {
            tracker.release(this);
        }
    }
}
