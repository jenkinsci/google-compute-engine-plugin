/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.jenkins.plugins.computeengine.integration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.api.services.compute.model.Instance;
import com.google.api.services.compute.model.Operation;
import com.google.cloud.graphite.platforms.plugin.client.ComputeClient;
import com.google.common.collect.ImmutableList;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks, against a fake GCE client, that cleaning up after one integration test run only touches the VMs of that run,
 * also when teardown happens in a different Jenkins JVM than setup (a controller restart).
 */
class IntegrationRunTest {
    private static final Logger LOGGER = Logger.getLogger(IntegrationRunTest.class.getName());
    private static final String PROJECT = "project";
    private static final String ZONE = "zone";
    private static final String USER = "someone";
    /** The same test class, started by the same user: exactly what two runs have in common. */
    private static final Class<?> TEST_CLASS = IntegrationRunTest.class;

    /** The VMs in the fake project: name to labels. */
    private final Map<String, Map<String, String>> vms = new HashMap<>();

    private ComputeClient client;

    @BeforeEach
    void fakeClient() throws IOException {
        client = mock(ComputeClient.class);
        // Like GCE: a label filter matches the VMs that have all of the labels.
        when(client.listInstancesWithLabel(anyString(), any())).thenAnswer(invocation -> {
            Map<String, String> filter = invocation.getArgument(1);
            return vms.entrySet().stream()
                    .filter(vm -> vm.getValue().entrySet().containsAll(filter.entrySet()))
                    .map(vm -> new Instance().setName(vm.getKey()).setLabels(vm.getValue()))
                    .collect(ImmutableList.toImmutableList());
        });
        when(client.terminateInstanceAsync(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    vms.remove(invocation.<String>getArgument(2));
                    return new Operation().setName("op").setZone(ZONE);
                });
    }

    private void createVm(String name, Map<String, String> labels) {
        vms.put(name, labels);
    }

    private void cleanUp(Map<String, String> labels) throws IOException {
        IntegrationRun.deleteInstances(client, PROJECT, ZONE, true, labels, LOGGER);
    }

    /** What a Jenkins JVM started with the given JVM options sees as its system properties. */
    private static Function<String, String> systemPropertiesOf(String... javaOptions) {
        Map<String, String> properties = new HashMap<>();
        for (String option : javaOptions) {
            String keyValue = option.substring("-D".length());
            int eq = keyValue.indexOf('=');
            properties.put(keyValue.substring(0, eq), keyValue.substring(eq + 1));
        }
        return properties::get;
    }

    private static Map<String, String> labelsSeenBy(Function<String, String> jvmProperties) {
        return IntegrationRun.labels(TEST_CLASS, USER, IntegrationRun.resolve(jvmProperties));
    }

    @Test
    void cleanupOfOneRunLeavesTheVmsOfAnotherRunOfTheSameTestAlone() throws Exception {
        var runA = labelsSeenBy(systemPropertiesOf(IntegrationRun.javaOption(IntegrationRun.newRunId())));
        var runB = labelsSeenBy(systemPropertiesOf(IntegrationRun.javaOption(IntegrationRun.newRunId())));
        createVm("a-1", runA);
        createVm("a-2", runA);
        createVm("b-1", runB);

        cleanUp(runA);

        assertThat(vms.keySet(), containsInAnyOrder("b-1"));
    }

    @Test
    void cleanupAfterRestartFindsTheVmsOfItsOwnRunAndLeavesOtherRunsAlone() throws Exception {
        // The driver generates ONE run ID and hands it to the Jenkins JVM, before and after the restart.
        String jenkinsJvmOption = IntegrationRun.javaOption(IntegrationRun.newRunId());
        var otherRun = labelsSeenBy(systemPropertiesOf(IntegrationRun.javaOption(IntegrationRun.newRunId())));
        createVm("other-run", otherRun);

        // JVM 1: the test sets up and provisions a VM.
        var beforeRestart = labelsSeenBy(systemPropertiesOf(jenkinsJvmOption));
        createVm("agent-1", beforeRestart);

        // Jenkins restarts: JVM 2 is a new process with the same JVM options, and runs the teardown.
        var afterRestart = labelsSeenBy(systemPropertiesOf(jenkinsJvmOption));
        assertThat("teardown after the restart must use the labels of the setup", afterRestart, equalTo(beforeRestart));
        assertThat(afterRestart, not(equalTo(otherRun)));
        cleanUp(afterRestart);

        assertThat(vms.keySet(), containsInAnyOrder("other-run"));
    }

    @Test
    void cleanupDoesNotTouchVmsOfOtherTestClassesOrUsersInTheSameRun() throws Exception {
        String runId = IntegrationRun.newRunId();
        var mine = IntegrationRun.labels(TEST_CLASS, USER, runId);
        createVm("mine", mine);
        createVm("other-class", IntegrationRun.labels(String.class, USER, runId));
        createVm("other-user", IntegrationRun.labels(TEST_CLASS, "someone-else", runId));

        cleanUp(mine);

        assertThat(vms.keySet(), containsInAnyOrder("other-class", "other-user"));
    }

    @Test
    void cleanupWithNothingToDeleteIsANoop() throws Exception {
        createVm("b-1", IntegrationRun.labels(TEST_CLASS, USER, IntegrationRun.newRunId()));
        var runA = IntegrationRun.labels(TEST_CLASS, USER, IntegrationRun.newRunId());

        cleanUp(runA);

        assertThat(client.listInstancesWithLabel(PROJECT, runA), empty());
        assertThat(vms.keySet(), containsInAnyOrder("b-1"));
    }

    @Test
    void runIdGeneratedInsideEachJvmWouldNotSurviveARestart() {
        // This is why the ID is generated by the driver and only read by the Jenkins JVMs.
        var jvm1 = labelsSeenBy(systemPropertiesOf());
        var jvm2 = labelsSeenBy(systemPropertiesOf());
        assertThat(jvm2, not(equalTo(jvm1)));
    }

    @Test
    void generatedRunIdsAreUniqueAndValidGceLabelValues() {
        Set<String> ids = new HashSet<>();
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            all.add(IntegrationRun.newRunId());
        }
        ids.addAll(all);
        assertThat(ids.size(), equalTo(all.size()));
        assertThat(
                all.stream()
                        .filter(id -> !id.matches("[a-z0-9][a-z0-9_-]{0,62}"))
                        .collect(Collectors.toList()),
                empty());
    }

    @Test
    void runIdFromTheDriverIsUsedAsIs() {
        assertThat(IntegrationRun.resolve(systemPropertiesOf("-Dgce.it.run.id=my-run-1")), equalTo("my-run-1"));
    }

    @Test
    void invalidRunIdIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> IntegrationRun.resolve(systemPropertiesOf("-Dgce.it.run.id=Not Valid")));
    }
}
