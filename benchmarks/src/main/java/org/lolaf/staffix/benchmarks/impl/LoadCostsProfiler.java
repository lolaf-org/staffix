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
package org.lolaf.staffix.benchmarks.impl;

import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.profile.InternalProfiler;
import org.openjdk.jmh.results.AggregationPolicy;
import org.openjdk.jmh.results.IterationResult;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.ScalarResult;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Puts what a load benchmark measured during an iteration into JMH's results, averaged over the iterations: JMH's own
 * auxiliary counters can only be added up. Run with {@code -prof} and this class's name.
 */
public class LoadCostsProfiler implements InternalProfiler {

    private static final List<ScalarResult> ITERATION_COSTS = new ArrayList<>();

    static synchronized void report(String name, double value, String unit) {
        ITERATION_COSTS.add(new ScalarResult("load." + name, value, unit, AggregationPolicy.AVG));
    }

    private static synchronized List<ScalarResult> takeIterationCosts() {
        List<ScalarResult> costs = new ArrayList<>(ITERATION_COSTS);
        ITERATION_COSTS.clear();
        return costs;
    }

    @Override
    public void beforeIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams) {
        takeIterationCosts();
    }

    @Override
    public Collection<? extends Result<?>> afterIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams,
                                                          IterationResult result) {
        return takeIterationCosts();
    }

    @Override
    public String getDescription() {
        return "What a load benchmark measured during each iteration";
    }
}
