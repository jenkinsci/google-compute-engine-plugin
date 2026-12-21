package com.google.jenkins.plugins.computeengine.integration;

import static com.google.jenkins.plugins.computeengine.integration.ITUtil.LABEL;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.NULL_TEMPLATE;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.NUM_EXECUTORS;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.getLabel;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.initCloud;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.initCredentials;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.instanceConfigurationBuilder;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.runIdOption;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.teardownResources;
import static com.google.jenkins.plugins.computeengine.integration.ITUtil.windows;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.google.jenkins.plugins.computeengine.ComputeEngineCloud;
import com.google.jenkins.plugins.computeengine.ComputeEngineInstance;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.PrefixedOutputStream;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

@Timeout(value = 10, unit = TimeUnit.MINUTES)
class ComputeEngineCloudRestartIT {
    private static final Logger LOGGER = Logger.getLogger(ComputeEngineCloudRestartIT.class.getName());
    private static final Map<String, String> GOOGLE_LABELS = getLabel(ComputeEngineCloudRestartIT.class);
    private static final String JOB_NAME = "long-running";
    private static final String AGENT_READY_MESSAGE = "agent is running the build";
    private static final String STARTED_MARKER = "started";
    private static final String RELEASE_MARKER = "release";
    private static final String LAUNCH_TIMEOUT_SECONDS = "120";
    private static final Duration AGENT_RECONNECT_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    private static final String RESUMED_BUILD_WAITS_FOR_AGENT_LIKE_PRODUCTION =
            "-Dorg.jenkinsci.plugins.workflow.support.pickles.ExecutorPickle.timeoutForNodeMillis="
                    + AGENT_RECONNECT_TIMEOUT.toMillis();
    private static final String PROVISION_WITHOUT_LOAD_STATISTICS_DELAY = "-Dhudson.model.LoadStatistics.clock=500";

    @RegisterExtension
    private final RealJenkinsExtension rj = new RealJenkinsExtension().withColor(PrefixedOutputStream.Color.BLUE);

    @BeforeEach
    void init() throws Throwable {
        assumeFalse(windows);
        rj.javaOptions(
                        RESUMED_BUILD_WAITS_FOR_AGENT_LIKE_PRODUCTION,
                        PROVISION_WITHOUT_LOAD_STATISTICS_DELAY,
                        runIdOption())
                .withLogger(ComputeEngineInstance.class, Level.FINE);
        rj.startJenkins();
        rj.runRemotely(r -> {
            initCredentials(r);
            var cloud = initCloud(r);
            cloud.setNoDelayProvisioning(true);
            var instanceConfig = instanceConfigurationBuilder()
                    .numExecutorsStr(NUM_EXECUTORS)
                    .labels(LABEL)
                    .oneShot(true)
                    .createSnapshot(false)
                    .template(NULL_TEMPLATE)
                    .googleLabels(GOOGLE_LABELS)
                    .launchTimeoutSecondsStr(LAUNCH_TIMEOUT_SECONDS)
                    .cloud(cloud)
                    .build();
            cloud.setConfigurations(List.of(instanceConfig));
        });
    }

    @AfterEach
    void tearDown() throws Throwable {
        if (!rj.isAlive()) {
            return;
        }
        rj.runRemotely(j -> {
            var cloud = (ComputeEngineCloud) j.jenkins.clouds.getByName("gce-integration");
            teardownResources(cloud.getClient(), GOOGLE_LABELS, LOGGER);
        });
    }

    @Test
    void busyAgentConnectedLongerThanLaunchTimeoutSurvivesControllerRestart() throws Throwable {
        var agentName = rj.runRemotely(ComputeEngineCloudRestartIT::startBuildAndWaitPastLaunchTimeout);

        rj.stopJenkins();
        rj.startJenkins();

        rj.runRemotely(ComputeEngineCloudRestartIT::assertAgentKeptAndBuildResumes, agentName);
    }

    private static String startBuildAndWaitPastLaunchTimeout(JenkinsRule j) throws Exception {
        var job = j.createProject(WorkflowJob.class, JOB_NAME);
        job.setDefinition(
                new CpsFlowDefinition("""
                node('%s') {
                    writeFile file: '%s', text: ''
                    echo '%s'
                    sh 'while [ ! -f %s ]; do sleep 1; done'
                }
                """.formatted(LABEL, STARTED_MARKER, AGENT_READY_MESSAGE, RELEASE_MARKER), true));
        LOGGER.info("Scheduling " + JOB_NAME);
        var run = job.scheduleBuild2(0).waitForStart();
        j.waitForMessage(AGENT_READY_MESSAGE, run);

        var agent = agentOf(j);
        var launchTimeoutElapsedAt = agent.getProvisionedAtMillis() + agent.getLaunchTimeoutMillis();
        LOGGER.info("Waiting until agent " + agent.getNodeName() + " has been around longer than its launch timeout");
        await("agent should outlive its launch timeout before the restart")
                .atMost(Duration.ofMillis(agent.getLaunchTimeoutMillis()).plusMinutes(1))
                .pollInterval(POLL_INTERVAL)
                .until(() -> System.currentTimeMillis() > launchTimeoutElapsedAt);
        return agent.getNodeName();
    }

    private static void assertAgentKeptAndBuildResumes(JenkinsRule j, String agentName) throws Exception {
        var agent = (ComputeEngineInstance) j.jenkins.getNode(agentName);
        assertNotNull(agent, "agent that was running a build before the restart should not be removed");

        var cloud = (ComputeEngineCloud) j.jenkins.clouds.getByName("gce-integration");
        assertNotNull(
                cloud.getClient().getInstance(cloud.getProjectId(), agent.getZone(), agentName),
                "VM should still exist in GCP after the restart");

        await("agent should reconnect after the restart")
                .atMost(AGENT_RECONNECT_TIMEOUT)
                .pollInterval(POLL_INTERVAL)
                .until(() -> {
                    var computer = agent.toComputer();
                    return computer != null && computer.isOnline();
                });

        var job = j.jenkins.getItemByFullName(JOB_NAME, WorkflowJob.class);
        WorkflowRun run = job.getBuildByNumber(1);
        var workspace = agent.getWorkspaceFor(job);
        assertTrue(
                workspace.child(STARTED_MARKER).exists(),
                "build workspace on the agent should be " + workspace.getRemote());
        workspace.child(RELEASE_MARKER).touch(System.currentTimeMillis());
        j.assertBuildStatusSuccess(j.waitForCompletion(run));
    }

    private static ComputeEngineInstance agentOf(JenkinsRule j) {
        var agents = j.jenkins.getNodes().stream()
                .filter(ComputeEngineInstance.class::isInstance)
                .map(ComputeEngineInstance.class::cast)
                .toList();
        assertThat("expecting exactly one GCE agent", agents, hasSize(1));
        return agents.get(0);
    }
}
