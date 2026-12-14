/*
 --------------------------------------------------------------------------------
 SPADE - Support for Provenance Auditing in Distributed Environments.
 Copyright (C) 2026 SRI International

 This program is free software: you can redistribute it and/or
 modify it under the terms of the GNU General Public License as
 published by the Free Software Foundation, either version 3 of the
 License, or (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with this program. If not, see <http://www.gnu.org/licenses/>.
 --------------------------------------------------------------------------------
 */
package spade.transformer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static spade.transformer.ContainerTrace.HOST;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import spade.core.AbstractEdge;
import spade.core.AbstractTransformer;
import spade.core.AbstractVertex;
import spade.core.Edge;
import spade.core.Graph;
import spade.core.HashHelper;
import spade.core.Vertex;
import spade.query.quickgrail.core.AbstractQueryEnvironment;
import spade.query.quickgrail.core.Instruction;
import spade.query.quickgrail.core.Program;
import spade.query.quickgrail.core.QuickGrailQueryResolver;
import spade.query.quickgrail.instruction.TransformGraph;
import spade.query.quickgrail.parser.DSLParserWrapper;
import spade.reporter.audit.OPMConstants;
import spade.transformer.ContainerTrace.DockerExec;
import spade.transformer.ContainerTrace.DockerRun;
import spade.transformer.ContainerTrace.Process;

/**
 * {@link ContainerLabels} on synthetic traces modeled on the Audit reporter's
 * source code (see {@link ContainerTrace}). Every scenario runs on traces
 * recorded four ways: by a kernel module with or without the fix F7, and by a
 * reporter with or without the fix F17 (CONTAINER_LABELS_BUGS.md, beside
 * ContainerLabels.java). Without F7, the version after unshare(CLONE_NEWPID)
 * has `children pid namespace` 4294967295 instead of the new namespace's ID;
 * without F17, an execve version has the namespaces the process was created
 * with, even after an unshare or setns.
 */
public class ContainerLabelsTest{

	@Nested
	class ModuleWithF7ReporterWithF17 extends Scenarios{
		ModuleWithF7ReporterWithF17(){
			super(false, false);
		}
	}

	@Nested
	class ModuleWithoutF7ReporterWithF17 extends Scenarios{
		ModuleWithoutF7ReporterWithF17(){
			super(true, false);
		}
	}

	@Nested
	class ModuleWithF7ReporterWithoutF17 extends Scenarios{
		ModuleWithF7ReporterWithoutF17(){
			super(false, true);
		}
	}

	@Nested
	class ModuleWithoutF7ReporterWithoutF17 extends Scenarios{
		ModuleWithoutF7ReporterWithoutF17(){
			super(true, true);
		}
	}

	////////////////////////////////////////////////////////////////////////////
	// The transformer's contract

	@Test
	public void create_findsTheTransformerByName(){
		assertFalse(AbstractTransformer.create("ContainerLabels").error);
		assertTrue(AbstractTransformer.create("ContainerLabels").result instanceof ContainerLabels);
	}

	@Test
	public void initialize_withoutArguments_takesTheKernelsHostPidNamespace(){
		final ContainerTrace trace = new ContainerTrace();
		final DockerRun run = trace.dockerRun(trace.preexisting("containerd-shim", "1200"), "4026532270", 4100, "sh");
		final ContainerLabels transformer = new ContainerLabels();

		assertTrue(transformer.initialize(""));

		// include/linux/proc_ns.h: PROC_PID_INIT_INO = 0xEFFFFFFCU
		assertEquals(Long.toString(0xEFFFFFFCL), ContainerLabels.PROC_PID_INIT_INO);
		assertNotNull(labelsOf(transformer.transform(trace.graph)).get(run.application.hash));
	}

	@Test
	public void initialize_withoutArguments_neverLabelsHostProcesses(){
		// A fork of a host process whose argument reads as CLONE_NEWPID (see ContainerLabels)
		final ContainerTrace trace = new ContainerTrace();
		trace.spawn(trace.preexisting("bash", "800"), "bash", "801", "CLONE_NEWPID|SIGCHLD", ContainerTrace.HOST);
		final ContainerLabels transformer = new ContainerLabels();
		transformer.initialize("");

		assertTrue(labelsOf(transformer.transform(trace.graph)).isEmpty());
	}

	@Test
	public void initialize_hostPidNamespaceArgument_namesTheHost(){
		// With the container's namespace given as the host's, nothing in it is a container
		final ContainerTrace trace = new ContainerTrace();
		trace.dockerRun(trace.preexisting("containerd-shim", "1200"), "4026532270", 4100, "sh");
		final ContainerLabels transformer = new ContainerLabels();

		assertTrue(transformer.initialize(ContainerLabels.ARGUMENT_HOST_PID_NAMESPACE + "=4026532270"));

		assertTrue(labelsOf(transformer.transform(trace.graph)).isEmpty());
	}

	@Test
	public void transform_beforeInitialize_fails(){
		assertThrows(IllegalStateException.class, () -> new ContainerLabels().transform(new Graph()));
	}

	@Test
	public void quickGrail_transformResolvesToATransformGraphInstruction(){
		final Program program = new QuickGrailQueryResolver().resolveProgram(
				new DSLParserWrapper().fromText("$labeled = $base.transform(ContainerLabels, '')"), environment());
		int found = 0;
		for(int i = 0; i < program.getInstructionsSize(); i++){
			final Instruction<? extends Serializable> instruction = program.getInstruction(i);
			if(instruction instanceof TransformGraph){
				found++;
				assertTrue(instruction.toString().contains("ContainerLabels"), instruction.toString());
			}
		}
		assertEquals(1, found, program.toString());
	}

	@Test
	public void everyOperationThatMakesANewVersion_staysInTheProcess(){
		// The setuid and setgid variants are written by name with simplify=false, and unit with units=true
		for(final String operation : new String[]{"setuid", "setreuid", "setresuid", "setfsuid",
				"setgid", "setregid", "setresgid", "setfsgid", "update", "unit"}){
			final ContainerTrace trace = new ContainerTrace(false);
			final DockerRun run = trace.dockerRun(trace.preexisting("containerd-shim", "1200"), "4026532270", 4100, "sh");
			final Process version = trace.newUser(run.application, operation, "1000");
			final Process child = trace.spawn(version, "sh", "4110", "SIGCHLD", "4026532270");

			final Map<String, String> labels = labelsOf(transform(trace.graph));

			assertNotNull(labels.get(run.application.hash), operation);
			assertEquals(labels.get(run.application.hash), labels.get(version.hash), operation);
			assertEquals(labels.get(run.application.hash), labels.get(child.hash), operation);
		}
	}

	@Test
	public void unsimplifiedTrace_vforkCreatesContainerProcessesToo(){
		final ContainerTrace trace = new ContainerTrace(false);
		final DockerRun run = trace.dockerRun(trace.preexisting("containerd-shim", "1200"), "4026532270", 4100, "sh");
		final Process child = trace.spawn(run.application, "sh", "4110", "CLONE_VM|CLONE_VFORK|SIGCHLD", "4026532270");
		assertEquals("vfork", trace.edge(child, run.application).getAnnotation(OPMConstants.EDGE_OPERATION));

		final Map<String, String> labels = labelsOf(transform(trace.graph));

		assertEquals(labels.get(run.application.hash), labels.get(child.hash));
		assertNotNull(labels.get(child.hash));
	}

	@Test
	public void edgeOfAnotherType_createsNoProcess(){
		final ContainerTrace trace = new ContainerTrace();
		final DockerRun run = trace.dockerRun(trace.preexisting("containerd-shim", "1200"), "4026532270", 4100, "sh");
		final Process child = trace.spawn(run.application, "sh", "4110", "SIGCHLD", "4026532270");
		trace.edge(child, run.application).addAnnotation(OPMConstants.TYPE, OPMConstants.USED);

		final Map<String, String> labels = labelsOf(transform(trace.graph));

		assertNotNull(labels.get(run.application.hash));
		assertNull(labels.get(child.hash));
	}

	@Test
	public void unsimplifiedTrace_exitGroupIsAnExitToo(){
		final ContainerTrace trace = new ContainerTrace(false);
		final Process shim = trace.preexisting("containerd-shim", "1200");
		final DockerRun run = trace.dockerRun(shim, "4026532270", 4100, "sh");
		trace.exit(run.application);
		assertEquals("exit_group", trace.edge(run.application, run.application).getAnnotation(OPMConstants.EDGE_OPERATION));
		final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh"); // into a container not known

		final Map<String, String> labels = labelsOf(transform(trace.graph));

		assertNotNull(labels.get(run.application.hash));
		assertNull(labels.get(exec.command.hash));
	}

	////////////////////////////////////////////////////////////////////////////

	abstract static class Scenarios{

		static final String CONTAINER = "4026532270", OTHER_CONTAINER = "4026532280", NESTED = "4026532290",
				DEEPER = "4026532300";

		private final boolean unnamedNewPidNamespaces, labelsRevertedAtExecve;
		ContainerTrace trace;
		Process shim;

		Scenarios(final boolean unnamedNewPidNamespaces, final boolean labelsRevertedAtExecve){
			this.unnamedNewPidNamespaces = unnamedNewPidNamespaces;
			this.labelsRevertedAtExecve = labelsRevertedAtExecve;
		}

		@BeforeEach
		void setUp(){
			trace = new ContainerTrace();
			if(unnamedNewPidNamespaces){
				trace.withUnnamedNewPidNamespaces();
			}
			if(labelsRevertedAtExecve){
				trace.withLabelsRevertedAtExecve();
			}
			shim = trace.preexisting("containerd-shim", "1200");
		}

		// ---------------------------------------------------------------------
		// Helpers

		/** The labels the transformer gives the trace: original vertex hash to container_id. */
		Map<String, String> labels(){
			return labelsOf(transform(trace.graph));
		}

		/** The container_id of the container whose init `creator` created. */
		String idOf(final Process init, final Process creator){
			final AbstractEdge creation = trace.edge(init, creator);
			return init.pidNamespace + ":" + creation.getAnnotation(OPMConstants.EDGE_TIME) + ":"
					+ creation.getAnnotation(OPMConstants.EDGE_EVENT_ID);
		}

		String idOf(final DockerRun run){
			return idOf(run.init, run.stage1Unshared);
		}

		/** Expected labels: each process given is labeled with the id. */
		static final class Expected{
			final Map<String, String> labels = new TreeMap<String, String>();

			Expected with(final String id, final Object... vertices){
				for(final Object vertex : vertices){
					labels.put(hash(vertex), id);
				}
				return this;
			}
		}

		static Expected expect(){
			return new Expected();
		}

		static void assertLabels(final Expected expected, final Map<String, String> actual){
			assertEquals(expected.labels, new TreeMap<String, String>(actual));
		}

		static Object[] inside(final DockerRun run){
			return run.application == null ? new Object[]{run.init, run.initCgroupUnshared, run.thread}
					: new Object[]{run.init, run.initCgroupUnshared, run.thread, run.application};
		}

		/** The vertex that the creation by `creator` made, for a process that has newer versions. */
		Object[] creationsOf(final Process version, final Process creator){
			for(final AbstractEdge edge : trace.graph.edgeSet()){
				if(edge.getParentVertex().bigHashCode().equals(creator.hash)
						&& version.pid.equals(edge.getChildVertex().getAnnotation(OPMConstants.PROCESS_PID))
						&& !creator.pid.equals(version.pid)){
					return new Object[]{edge.getChildVertex()};
				}
			}
			throw new IllegalStateException("No creation of " + version + " by " + creator);
		}

		static Object[] inside(final DockerExec exec){
			return new Object[]{exec.process, exec.command};
		}

		static Object[] all(final Object[]... groups){
			int size = 0;
			for(final Object[] group : groups){
				size += group.length;
			}
			final Object[] result = new Object[size];
			int i = 0;
			for(final Object[] group : groups){
				for(final Object member : group){
					result[i++] = member;
				}
			}
			return result;
		}

		// ---------------------------------------------------------------------
		// Container starts

		@Test
		void dockerRun_labelsTheInitAndEverythingItStarts(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final Process reloaded = trace.execve(run.application, "nginx-reloaded");
			trace.writes(worker, "/var/log/nginx/access.log");
			trace.exit(worker);

			// runc's processes on the host, the shim and the file are not labeled
			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, reloaded})), labels());
		}

		@Test
		void containerId_isTheNamespaceAndTheInitsCreationEvent(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractEdge creation = trace.edge(run.init, run.stage1Unshared);

			assertEquals(CONTAINER + ":" + creation.getAnnotation(OPMConstants.EDGE_TIME) + ":"
					+ creation.getAnnotation(OPMConstants.EDGE_EVENT_ID), labels().get(run.init.hash));
		}

		@Test
		void dockerExec_labelsTheProcessesItStartsWithTheContainersId(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");
			final Process child = trace.spawn(exec.command, "sh", "4210", "SIGCHLD", CONTAINER);

			// The runc process that entered stays on the host and is not labeled
			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec), new Object[]{child})), labels());
		}

		@Test
		void cloneWithNewPidNamespace_startsAContainer(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process child = trace.spawn(lxc, "lxc-start", "5001",
					"CLONE_NEWNS|CLONE_NEWPID|CLONE_NEWUTS|CLONE_NEWIPC|CLONE_NEWNET|SIGCHLD", CONTAINER);
			final Process init = trace.execve(child, "init");
			final Process gettyProcess = trace.spawn(init, "init", "5002", "SIGCHLD", CONTAINER);
			final Process getty = trace.execve(gettyProcess, "getty");

			// lxc-start stays on the host
			assertLabels(expect().with(idOf(child, lxc), child, init, gettyProcess, getty), labels());
		}

		@Test
		void cloneWithNewPidNamespaceButNoSigchld_isRecordedAsCloneAndStillFound(){
			final Process sandbox = trace.hostProgram("sandbox", 5100);
			final Process child = trace.spawn(sandbox, "sandbox", "5101", "CLONE_NEWPID|CLONE_NEWNS", CONTAINER);
			final Process app = trace.execve(child, "app");

			assertLabels(expect().with(idOf(child, sandbox), child, app), labels());
		}

		@Test
		void unshareThenExecve_theNewProgramsFirstChildIsTheInit(){
			// unshare --pid bash: without --fork, bash's first child becomes PID 1
			final Process tool = trace.hostProgram("unshare", 6100);
			final Process toolUnshared = trace.unshare(tool, "CLONE_NEWPID", CONTAINER);
			final Process shell = trace.execve(toolUnshared, "bash");
			final Process child = trace.spawn(shell, "bash", "6101", "SIGCHLD", CONTAINER);
			final Process ls = trace.execve(child, "ls");

			assertLabels(expect().with(idOf(child, shell), child, ls), labels());
		}

		@Test
		void creatorJoiningAnotherNamespaceFirst_stillStartsTheContainer(){
			final DockerRun other = trace.dockerRun(shim, OTHER_CONTAINER, 4100, "redis");
			final Process stage1 = trace.hostProgram("runc:[1:CHILD]", 4300);
			final Process joined = trace.setnsMount(stage1, other.init.mountNamespace);
			final Process unshared = trace.unshare(joined, "CLONE_NEWUTS|CLONE_NEWIPC|CLONE_NEWPID", CONTAINER);
			final Process init = trace.spawn(unshared, "runc:[1:CHILD]", "4301", "CLONE_PARENT|SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "app");

			assertLabels(expect().with(idOf(other), inside(other)).with(idOf(init, unshared), init, app), labels());
		}

		@Test
		void unshareWhoseNamespaceNeverGetsAProcess_startsNothing(){
			final Process sandbox = trace.hostProgram("sandbox", 6400);
			final Process unshared = trace.unshare(sandbox, "CLONE_NEWPID", CONTAINER);
			trace.exit(unshared);

			assertLabels(expect(), labels());
		}

		@Test
		void unshareOfAnotherTypeBeforeTheFirstChild_stillStartsTheContainer(){
			// The kernel refuses a second unshare(CLONE_NEWPID) here; an unshare of another type leaves
			// where the children go
			final Process sandbox = trace.hostProgram("sandbox", 6500);
			final Process unshared = trace.unshare(sandbox, "CLONE_NEWPID", CONTAINER);
			final Process privateMounts = trace.unshare(unshared, "CLONE_NEWNS", null);
			final Process init = trace.spawn(privateMounts, "sandbox", "6501", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "sh");

			assertLabels(expect().with(idOf(init, privateMounts), init, app), labels());
		}

		@Test
		void forkFlaggedWithANewPidNamespace_whoseChildStaysInItsParentsNamespace_startsNothing(){
			// The reporter writes the first argument of fork and vfork as flags too
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process grandchild = trace.spawn(worker, "nginx", "4111", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, grandchild})), labels());
		}

		@Test
		void laterChildrenOfTheSameUnshare_joinTheContainer(){
			final Process sandbox = trace.hostProgram("sandbox", 6000);
			final Process unshared = trace.unshare(sandbox, "CLONE_NEWPID", CONTAINER);
			final Process first = trace.spawn(unshared, "sandbox", "6001", "SIGCHLD", CONTAINER);
			final Process second = trace.sameMillisecond().spawn(unshared, "sandbox", "6002", "SIGCHLD", CONTAINER);
			final Process firstApp = trace.execve(first, "sh");
			final Process helper = trace.execve(second, "helper");

			assertLabels(expect().with(idOf(first, unshared), first, second, firstApp, helper), labels());
		}

		@Test
		void processReturningToEarlierLabels_startsTwoContainersAndThenJoinsTheFirst(){
			final Process sandbox = trace.hostProgram("sandbox", 6200);
			final Process intoFirst = trace.unshare(sandbox, "CLONE_NEWPID", CONTAINER);
			final Process firstInit = trace.spawn(intoFirst, "sandbox", "6201", "SIGCHLD", CONTAINER);
			final Process firstApp = trace.execve(firstInit, "sh");
			final Process restored = trace.setnsPid(intoFirst, HOST);
			final Process intoSecond = trace.unshare(restored, "CLONE_NEWPID", OTHER_CONTAINER);
			final Process secondInit = trace.spawn(intoSecond, "sandbox", "6202", "SIGCHLD", OTHER_CONTAINER);
			final Process secondApp = trace.execve(secondInit, "sh");
			final Process rejoined = trace.setnsPid(trace.setnsPid(intoSecond, HOST), CONTAINER);
			final Process helper = trace.spawn(rejoined, "sandbox", "6203", "SIGCHLD", CONTAINER);
			final Process helperApp = trace.execve(helper, "helper");
			// The reporter reuses vertices for labels a process had before
			assertEquals(sandbox.hash, restored.hash);

			assertLabels(expect().with(idOf(firstInit, intoFirst), firstInit, firstApp, helper, helperApp)
					.with(idOf(secondInit, intoSecond), secondInit, secondApp), labels());
		}

		@Test
		void unshareBeforeTracing_labelsNothing(){
			// The namespace change happened before tracing, so the first child is not known as PID 1
			final Process tool = trace.preexisting("unshare", "3100");
			final Process child = trace.spawn(tool, "unshare", "3101", "SIGCHLD", CONTAINER);
			trace.execve(child, "sh");

			assertLabels(expect(), labels());
		}

		@Test
		void unshareIntoANamedNamespaceByAnUnobservedProcess_isTakenAsJoiningAndLabelsNothing(){
			// It may have been an unshare of another namespace type after an unshare(CLONE_NEWPID) before tracing
			final Process sandbox = trace.preexisting("sandbox", "3200");
			final Process unshared = trace.unobservedStep(sandbox, "unshare", HOST, CONTAINER);
			final Process child = trace.spawn(unshared, "sandbox", "3201", "SIGCHLD", CONTAINER);
			trace.execve(child, "sh");

			assertLabels(expect(), labels());
		}

		@Test
		void unshareNewPidByProcessWithUnobservedNamespaces_startsAContainerIfTheModuleHidesTheNewNamespace(){
			// sudo's child, whose creation was not recorded (F18), runs unshare --pid --fork
			final Process unshare = trace.execve(trace.preexisting("sudo", "3300"), "unshare");
			final Process unshared = trace.unobservedUnshareNewPid(unshare, CONTAINER);
			final Process init = trace.spawn(unshared, "unshare", "3301", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "sh");

			// A module without F7 hides the children's namespace only until its first process, so it is new.
			// A module with F7 names it, and then it may be older than this unshare.
			assertLabels(unnamedNewPidNamespaces ? expect().with(idOf(init, unshared), init, app) : expect(), labels());
		}

		@Test
		void unobservedUnshareNewPidThenExecve_startsAContainerIfTheModuleHidesTheNewNamespace(){
			// unshare --pid without --fork: the program's first child is the init
			final Process unshared = trace.unobservedUnshareNewPid(trace.preexisting("sudo", "3300"), CONTAINER);
			final Process program = trace.execve(unshared, "sh");
			final Process init = trace.spawn(program, "sh", "3301", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "sleep");

			assertLabels(unnamedNewPidNamespaces ? expect().with(idOf(init, program), init, app) : expect(), labels());
		}

		@Test
		void unobservedUnshareNewPidThenAnotherType_startsOneContainerIfTheModuleHidesTheNewNamespace(){
			final Process unshared = trace.unobservedUnshareNewPid(trace.preexisting("sudo", "3300"), CONTAINER);
			final Process tool = trace.execve(unshared, "unshare");
			// Without F17, the execve version has the unobserved namespaces the process was first seen with
			final Process ownMounts = tool.isObserved() ? trace.unshare(tool, "CLONE_NEWNS", null)
					: trace.unobservedStep(tool, "unshare", HOST, unshared.childrenPidNamespace);
			final Process init = trace.spawn(ownMounts, "unshare", "3301", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "sh");
			final Process second = trace.spawn(ownMounts, "unshare", "3302", "SIGCHLD", CONTAINER);

			assertLabels(unnamedNewPidNamespaces ? expect().with(idOf(init, ownMounts), init, app, second) : expect(),
					labels());
		}

		@Test
		void reusedNamespaceId_startedByAnUnobservedProcess_getsItsOwnIdIfTheModuleHidesTheNewNamespace(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.exit(first.application);
			// The creation of the second run's runc was lost (F8)
			final Process unshared = trace.unobservedUnshareNewPid(trace.preexisting("runc:[1:CHILD]", "4201"), CONTAINER);
			final Process init = trace.spawn(unshared, "runc:[1:CHILD]", "4202", "CLONE_PARENT|SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "redis");

			final DockerExec exec = trace.dockerExec(shim, app, 4300, "sh");

			// If that start is unclear, so is which container the exec entered
			final Expected expected = expect().with(idOf(first), inside(first));
			assertLabels(unnamedNewPidNamespaces
					? expected.with(idOf(init, unshared), all(new Object[]{init, app}, inside(exec))) : expected, labels());
		}

		@Test
		void unobservedUnshareNewPidThenSetnsOfAnotherType_isStillUnclear(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.exit(first.application);
			final Process unshared = trace.unobservedUnshareNewPid(trace.preexisting("sandbox", "4201"), CONTAINER);
			final Process init = trace.spawn(unshared, "sandbox", "4202", "SIGCHLD", CONTAINER);
			// The setns version names the namespace the children go to, as if it had joined it
			final Process otherMounts = trace.setnsMount(unshared, trace.newNamespace());
			final Process second = trace.spawn(
					unnamedNewPidNamespaces ? trace.unobservedStep(otherMounts, "setns", HOST, CONTAINER) : otherMounts,
					"sandbox", "4203", "SIGCHLD", CONTAINER);

			final Map<String, String> labels = labels();

			assertLabels(unnamedNewPidNamespaces
					? expect().with(idOf(first), inside(first)).with(idOf(init, unshared), init, second)
					: expect().with(idOf(first), inside(first)), labels);
		}

		@Test
		void cloneWithNewPidNamespaceByAnUnobservedProcess_startsAContainer(){
			final Process browser = trace.preexisting("chrome", "3400");
			final Process init = trace.spawn(browser, "chrome", "3401", "CLONE_NEWPID|CLONE_NEWNET|SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, browser), init), labels());
		}

		@Test
		void cloneWithNewPidNamespace_showsThatTheCreatorsOtherChildrenGoToItsOwn(){
			// The creator's earlier steps are not known, but the kernel allows this clone only then
			final Process daemon = trace.preexisting("daemon", "3000");
			final Process first = trace.spawn(daemon, "daemon", "3001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process unshared = trace.unobservedUnshareNewPid(daemon, OTHER_CONTAINER);
			final Process second = trace.spawn(unshared, "daemon", "3002", "SIGCHLD", OTHER_CONTAINER);

			assertLabels(expect().with(idOf(first, daemon), first).with(idOf(second, unshared), second), labels());
		}

		@Test
		void forkWhoseArgumentReadsAsNewPidNamespace_startsNothing(){
			// The reporter writes the first argument of fork and vfork, which is not flags, as flags
			final Process host = trace.preexisting("bash", "3500");
			trace.spawn(host, "bash", "3501", "CLONE_NEWPID|SIGCHLD", HOST);
			final Process insideOldContainer = trace.preexisting("busybox", "3600");
			final Process child = trace.spawn(insideOldContainer, "busybox", "3601", "SIGCHLD", CONTAINER);
			trace.edge(child, insideOldContainer).addAnnotation(OPMConstants.EDGE_FLAGS, "CLONE_NEWPID|CLONE_FS");
			// An argument of -1 has every flag; the kernel refuses CLONE_THREAD with CLONE_NEWPID
			trace.spawn(trace.preexisting("busybox", "3700"), "busybox", "3701",
					"CLONE_NEWPID|CLONE_THREAD|CLONE_VM|SIGCHLD", CONTAINER);

			assertLabels(expect(), labels());
		}

		@Test
		void forkWhoseArgumentReadsAsNewPidNamespace_intoTheCreatedNamespace_changesNothing(){
			final Process creator = trace.unshare(trace.hostProgram("sandbox", 5000), "CLONE_NEWPID", CONTAINER);
			final Process init = trace.spawn(creator, "sandbox", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process second = trace.spawn(creator, "sandbox", "5002", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process third = trace.spawn(creator, "sandbox", "5003", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, creator), init, second, third), labels());
		}

		@Test
		void forkWhoseArgumentReadsAsNewPidNamespace_afterJoiningAContainer_isAnEntry(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("nsenter", 5000), CONTAINER);
			final Process entered = trace.spawn(joined, "nsenter", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{entered, worker})), labels());
		}

		@Test
		void setuidAndSetgidVersions_areOfTheSameProcess(){
			// docker run --user: runc's init changes its group and user, then runs the program
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, null);
			final Process newGroup = trace.newUser(run.initCgroupUnshared, "setgid", "999");
			final Process newUser = trace.setuid(newGroup, "1000");
			final Process app = trace.execve(newUser, "postgres");
			final Process noticed = trace.newUser(app, "update", "1001");
			final Process worker = trace.spawn(noticed, "postgres", "4110", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run),
					new Object[]{newGroup, newUser, app, noticed, worker})), labels());
		}

		@Test
		void setuidBetweenTheUnshareAndTheFirstChild_stillStartsTheContainer(){
			final Process unshared = trace.unshare(trace.hostProgram("sandbox", 5000), "CLONE_NEWPID", CONTAINER);
			final Process user = trace.setuid(unshared, "1000");
			final Process init = trace.spawn(user, "sandbox", "5001", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "sh");

			assertLabels(expect().with(idOf(init, user), init, app), labels());
		}

		@Test
		void setnsOfAnotherTypeBeforeTheFirstChild_stillStartsTheContainer(){
			final Process unshared = trace.unshare(trace.hostProgram("sandbox", 5000), "CLONE_NEWPID", CONTAINER);
			final Process otherNetwork = trace.setnsMount(unshared, trace.newNamespace());
			final Process init = trace.spawn(otherNetwork, "sandbox", "5001", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, otherNetwork), init), labels());
		}

		@Test
		void unshareOfAnotherTypeAfterTheInit_startsNoSecondContainer(){
			final Process program = trace.execve(
					trace.unshare(trace.hostProgram("unshare", 5000), "CLONE_NEWPID", CONTAINER), "sh");
			final Process init = trace.spawn(program, "sh", "5001", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(init, "app");
			// The module reports the created namespace again, also if the execve version lost it (F17)
			final Process ownMounts = trace.unobservedStep(program, "unshare", HOST, CONTAINER);
			final Process second = trace.spawn(ownMounts, "sh", "5002", "SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(app, "app", "5003", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, program), init, app, second, worker), labels());
		}

		@Test
		void joiningAContainerThenExecveAndUnshareOfAnotherType_entersTheContainer(){
			// nsenter --no-fork --pid unshare --mount sh
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process tool = trace.execve(
					trace.setnsPid(trace.hostProgram("nsenter", 5000), CONTAINER), "unshare");
			final Process ownMounts = trace.unobservedStep(tool, "unshare", HOST, CONTAINER);
			final Process entered = trace.spawn(ownMounts, "unshare", "5001", "SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec), new Object[]{entered, worker})),
					labels());
		}

		@Test
		void creatorJoiningAnotherContainerLater_entersThatOne(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process other = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", OTHER_CONTAINER);
			final Process creator = trace.unshare(trace.hostProgram("sandbox", 6000), "CLONE_NEWPID", CONTAINER);
			final Process init = trace.spawn(creator, "sandbox", "6001", "SIGCHLD", CONTAINER);
			final Process joined = trace.setnsPid(creator, OTHER_CONTAINER);
			final Process entered = trace.spawn(joined, "sandbox", "6002", "SIGCHLD", OTHER_CONTAINER);

			assertLabels(expect().with(idOf(other, lxc), other, entered).with(idOf(init, creator), init), labels());
		}

		@Test
		void joinerWhoseOwnLaterNamespaceGetsTheSameId_keepsBothContainersApart(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process first = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process tool = trace.hostProgram("tool", 6000);
			final Process joined = trace.setnsPid(tool, CONTAINER);
			final Process entered = trace.spawn(joined, "tool", "6001", "SIGCHLD", CONTAINER);
			final Process restored = trace.setnsPid(joined, HOST);
			trace.exit(first);
			final Process creator = trace.unshare(restored, "CLONE_NEWPID", CONTAINER);
			final Process second = trace.spawn(creator, "tool", "6002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(first, lxc), first, entered).with(idOf(second, creator), second), labels());
		}

		@Test
		void creationThatAlreadyShowsTheChildsOwnUnshare_stillStartsTheContainer(){
			// The module reads a new process's namespaces after the clone, when it may have run already
			final Process tool = trace.hostProgram("runc", 5000);
			final Process raced = trace.spawnAlreadyUnshared(tool, "runc", "5001", "SIGCHLD", CONTAINER);
			final Process unshared = trace.unobservedUnshareNewPid(raced, CONTAINER);
			final Process init = trace.spawn(unshared, "runc", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, unshared), init), labels());
		}

		@Test
		void firstProcessOfTheNamespaceMissingFromTheInput_theNextOneCountsAsTheStart(){
			// The limit in ContainerLabels's Javadoc
			final Process creator = trace.unshare(trace.hostProgram("sandbox", 5000), "CLONE_NEWPID", CONTAINER);
			final Process init = trace.spawn(creator, "sandbox", "5001", "SIGCHLD", CONTAINER);
			final Process second = trace.spawn(creator, "sandbox", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(second, creator), second),
					labelsOf(transform(without(trace.graph, trace.edge(init, creator)))));
		}

		@Test
		void missingNamespaceStep_startsNothing(){
			// A child elsewhere than its creator's children go, by what the input has
			final Process tool = trace.hostProgram("sandbox", 5000);
			final Process child = trace.spawn(tool, "sandbox", "5001", "SIGCHLD", CONTAINER);
			trace.execve(child, "sh");
			final Process ownMounts = trace.unobservedStep(tool, "unshare", HOST, CONTAINER);
			trace.spawn(ownMounts, "sandbox", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect(), labels());
		}

		@Test
		void processSeenInTwoNamespaces_withoutOneAtItsCreation_startsNothing(){
			// Two processes with one host pid: which of them called the first unshare is not certain
			final Process child = trace.spawn(trace.hostProgram("sandbox", 5000), "sandbox", "5001", "SIGCHLD",
					ContainerTrace.UNREADABLE);
			final Process unshared = trace.unobservedStep(child, "unshare", HOST, CONTAINER);
			trace.spawn(unshared, "sandbox", "5002", "SIGCHLD", CONTAINER);
			trace.unobservedStep(unshared, "unshare", OTHER_CONTAINER, OTHER_CONTAINER);

			assertLabels(expect(), labels());
		}

		@Test
		void processWithTwoRecordedCreations_isLeft(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			trace.spawn(worker, "nginx", "4111", "SIGCHLD", CONTAINER);
			trace.alsoCreatedBy(worker, run.thread);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		// ---------------------------------------------------------------------
		// Threads: audit records name the process, but each thread has its own namespace for children

		@Test
		void anotherThreadCreatingInTheProcesssNamespace_changesNothingForTheCreatorsThread(){
			final Process unshared = trace.unshare(trace.hostProgram("runtime", 5000), "CLONE_NEWPID", CONTAINER);
			trace.spawn(unshared, "runtime", "5001", "CLONE_VM|CLONE_THREAD", HOST);
			final Process init = trace.spawn(unshared, "runtime", "5002", "SIGCHLD", CONTAINER);
			trace.spawn(unshared, "runtime", "5003", "SIGCHLD", HOST);
			final Process ownMounts = trace.unshare(unshared, "CLONE_NEWNS", null);
			final Process second = trace.spawn(ownMounts, "runtime", "5004", "SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(init, "runtime", "5005", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, unshared), init, second, worker), labels());
		}

		@Test
		void anotherThreadsUnshareWhileTheProcessHasJoinedAContainer_isUnclear(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("runtime", 5000), CONTAINER);
			final Process entered = trace.spawn(joined, "runtime", "5001", "SIGCHLD", CONTAINER);
			final Process stepped = trace.unshare(joined, "CLONE_NEWPID", OTHER_CONTAINER);
			trace.spawn(stepped, "runtime", "5002", "SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{entered, worker})), labels());
		}

		@Test
		void anotherThreadsNewNamespaceWhileTheProcessHasJoinedAContainer_isUnclear(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("runtime", 5000), CONTAINER);
			trace.spawn(trace.unshare(joined, "CLONE_NEWPID", OTHER_CONTAINER), "runtime", "5001", "SIGCHLD",
					OTHER_CONTAINER);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void anotherThreadsNewNamespaceAfterTheContainersStart_startsNoSecondContainerOfTheFirstsId(){
			final Process unshared = trace.unshare(trace.hostProgram("runtime", 5000), "CLONE_NEWPID", CONTAINER);
			final Process init = trace.spawn(unshared, "runtime", "5001", "SIGCHLD", CONTAINER);
			final Process stepped = trace.unshare(unshared, "CLONE_NEWPID", OTHER_CONTAINER);
			trace.spawn(stepped, "runtime", "5002", "SIGCHLD", CONTAINER);
			final Process worker = trace.spawn(init, "runtime", "5003", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, unshared), init, worker), labels());
		}

		@Test
		void anotherThreadCreatingInTheProcesssNamespace_changesNothingForTheJoinersThread(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("runtime", 5000), CONTAINER);
			trace.spawn(joined, "runtime", "5001", "CLONE_VM|CLONE_THREAD", HOST);
			final Process entered = trace.spawn(joined, "runtime", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{entered})), labels());
		}

		@Test
		void anotherThreadsCloneWithNewPidNamespace_whileTheProcessHasJoinedAContainer_startsAContainer(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("runtime", 5000), CONTAINER);
			final Process init = trace.spawn(joined, "runtime", "5001", "CLONE_NEWPID|SIGCHLD", OTHER_CONTAINER);

			assertLabels(expect().with(idOf(run), inside(run)).with(idOf(init, joined), init), labels());
		}

		// ---------------------------------------------------------------------
		// A kernel module without F2 records no namespaces for a call made in a container

		@Test
		void unshareInAContainerWithoutARecord_startsTheNestedContainer(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process tool = trace.execve(trace.spawn(run.application, "sh", "4120", "SIGCHLD", CONTAINER), "unshare");
			final Process unshared = trace.unshare(tool, "CLONE_NEWNS|CLONE_NEWPID", NESTED);
			final Process init = trace.spawn(unshared, "unshare", "4121", "SIGCHLD", NESTED);
			final Process second = trace.spawn(unshared, "unshare", "4122", "SIGCHLD", NESTED);

			assertNull(unshared.pidNamespace);
			assertLabels(expect().with(idOf(run), all(inside(run), creationsOf(tool, run.application), new Object[]{tool, unshared}))
					.with(idOf(init, unshared), init, second), labels());
		}

		@Test
		void otherStepsInAContainerWithoutARecord_leaveTheProcessInIt(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process ownMounts = trace.unshare(run.application, "CLONE_NEWNS", null);
			final Process child = trace.spawn(ownMounts, "sh", "4120", "SIGCHLD", CONTAINER);
			final Process otherMounts = trace.setnsMount(ownMounts, trace.newNamespace());
			final Process later = trace.spawn(otherMounts, "sh", "4121", "SIGCHLD", CONTAINER);
			final Process init = trace.spawn(otherMounts, "sh", "4122", "CLONE_NEWPID|SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{ownMounts, child, otherMounts, later}))
					.with(idOf(init, otherMounts), init), labels());
		}

		@Test
		void setnsInAContainerWithoutARecord_entersTheNestedContainer(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process nested = trace.spawn(run.application, "sh", "4120", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process joined = trace.setnsPid(run.application, NESTED);
			final Process entered = trace.spawn(joined, "sh", "4121", "SIGCHLD", NESTED);
			// While its children go there, an unshare can only be of another type
			final Process ownMounts = trace.unshare(joined, "CLONE_NEWNS", null);
			final Process second = trace.spawn(ownMounts, "sh", "4122", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{joined, ownMounts}))
					.with(idOf(nested, run.application), nested, entered, second), labels());
		}

		@Test
		void unshareOfAnotherTypeBeforeTheFirstChildWithoutARecord_stillStartsTheNestedContainer(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process unshared = trace.unshare(trace.unshare(run.application, "CLONE_NEWPID", NESTED),
					"CLONE_NEWNS", null);
			final Process init = trace.spawn(unshared, "sh", "4121", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{unshared}))
					.with(idOf(init, unshared), init), labels());
		}

		@Test
		void childInTheOwnNamespaceAfterAnUnshareWithoutARecord_showsItWasOfAnotherType(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process nested = trace.spawn(run.application, "sh", "4120", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process ownMounts = trace.unshare(run.application, "CLONE_NEWNS", null);
			final Process child = trace.spawn(ownMounts, "sh", "4121", "SIGCHLD", CONTAINER);
			final Process joined = trace.setnsPid(ownMounts, NESTED);
			final Process entered = trace.spawn(joined, "sh", "4122", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{ownMounts, child, joined}))
					.with(idOf(nested, run.application), nested, entered), labels());
		}

		@Test
		void childInTheOwnNamespaceAfterASetnsWithoutARecord_showsItWasOfAnotherType(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process otherMounts = trace.setnsMount(run.application, trace.newNamespace());
			final Process child = trace.spawn(otherMounts, "sh", "4121", "SIGCHLD", CONTAINER);
			final Process unshared = trace.unshare(otherMounts, "CLONE_NEWPID", NESTED);
			final Process init = trace.spawn(unshared, "sh", "4122", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{otherMounts, child, unshared}))
					.with(idOf(init, unshared), init), labels());
		}

		@Test
		void cloneWithNewPidNamespaceAfterASetnsWithoutARecord_startsTheNestedContainer(){
			// The kernel allows it only while the process's children go to its own namespace
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process otherMounts = trace.setnsMount(run.application, trace.newNamespace());
			final Process init = trace.spawn(otherMounts, "sh", "4121", "CLONE_NEWPID|SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{otherMounts}))
					.with(idOf(init, otherMounts), init), labels());
		}

		@Test
		void setnsAfterTheNestedContainersStartWithoutARecord_laterChildrenEnterARunningContainer(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process unshared = trace.unshare(run.application, "CLONE_NEWPID", NESTED);
			final Process init = trace.spawn(unshared, "sh", "4121", "SIGCHLD", NESTED);
			// No namespace without a process is left, so a child elsewhere joins one that has an init
			final Process stepped = trace.setnsMount(unshared, trace.newNamespace());
			final Process later = trace.spawn(stepped, "sh", "4122", "SIGCHLD", NESTED);
			final Process steppedAgain = trace.setnsMount(stepped, trace.newNamespace());
			final Process last = trace.spawn(steppedAgain, "sh", "4123", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{unshared, stepped, steppedAgain}))
					.with(idOf(init, unshared), init, later, last), labels());
		}

		@Test
		void setnsBeforeTheFirstChildInTheNewNamespaceWithoutARecord_isUnclear(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			// Its end is not recorded, so only the steps tell that the later child is not of it
			final Process earlier = trace.spawn(run.application, "sh", "4120", "CLONE_NEWPID|SIGCHLD", NESTED);
			// The setns may have joined a namespace, or left the children to the created one
			final Process stepped = trace.setnsMount(trace.unshare(run.application, "CLONE_NEWPID", NESTED),
					trace.newNamespace());
			trace.spawn(stepped, "sh", "4121", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{stepped}))
					.with(idOf(earlier, run.application), earlier), labels());
		}

		@Test
		void stepWithoutARecordByAProcessSeenWithoutItsCreation_isUnclear(){
			trace.withoutNamespaceRecordsInContainers();
			final Process seen = trace.firstSeen("sh", "4150", CONTAINER);
			trace.spawn(trace.unshare(seen, "CLONE_NEWNS", null), "sh", "4151", "SIGCHLD", NESTED);

			assertLabels(expect(), labels());
		}

		@Test
		void setnsThenUnshareInAContainerWithoutARecord_isUnclear(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			// Its end is not recorded, so only the steps tell that the later child is not of it
			final Process earlier = trace.spawn(run.application, "sh", "4120", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process stepped = trace.unshare(trace.setnsMount(run.application, trace.newNamespace()),
					"CLONE_NEWPID", NESTED);
			trace.spawn(stepped, "sh", "4121", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{stepped}))
					.with(idOf(earlier, run.application), earlier), labels());
		}

		@Test
		void severalSetnsInAContainerWithoutARecord_enterTheNestedContainer(){
			// As docker exec inside a container: one setns for each namespace type
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process nested = trace.spawn(run.application, "sh", "4120", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process joined = trace.setnsOthers(trace.setnsPid(run.application, NESTED), nested);
			final Process entered = trace.spawn(joined, "sh", "4121", "SIGCHLD", NESTED);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{joined}))
					.with(idOf(nested, run.application), nested, entered), labels());
		}

		@Test
		void cloneWithNewPidNamespaceAfterAnUnshareWithoutARecord_showsItWasOfAnotherType(){
			trace.withoutNamespaceRecordsInContainers();
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process ownMounts = trace.unshare(run.application, "CLONE_NEWNS", null);
			final Process first = trace.spawn(ownMounts, "sh", "4121", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process unshared = trace.unshare(ownMounts, "CLONE_NEWPID", DEEPER);
			final Process second = trace.spawn(unshared, "sh", "4122", "SIGCHLD", DEEPER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{ownMounts, unshared}))
					.with(idOf(first, ownMounts), first).with(idOf(second, unshared), second), labels());
		}

		@Test
		void setnsWithoutARecordByAProcessWhoseNamespaceIsNotKnown_isUnclear(){
			// A second container with the ID, whose start is not in the input: its process creates a
			// container, calls setns for another type, and creates in its own namespace
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process earlier = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process seen = trace.preexisting("sh", "3000");
			final Process init = trace.spawn(seen, "sh", "3001", "CLONE_NEWPID|SIGCHLD", NESTED);
			trace.spawn(trace.unobservedStep(seen, "setns", null, null), "sh", "3002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(earlier, lxc), earlier).with(idOf(init, seen), init), labels());
		}

		@Test
		void stepInAContainerStartedBeforeTracingWithoutARecord_startsNothing(){
			// Its own namespace is not known, so its child's namespace may be its own
			final Process old = trace.preexisting("sh", "3000");
			final Process stepped = trace.unobservedStep(old, "unshare", null, null);
			trace.spawn(stepped, "sh", "3001", "SIGCHLD", CONTAINER);
			final Process init = trace.spawn(stepped, "sh", "3002", "CLONE_NEWPID|SIGCHLD", NESTED);
			final Process steppedAgain = trace.unobservedStep(stepped, "unshare", null, null);
			trace.spawn(steppedAgain, "sh", "3003", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, stepped), init), labels());
		}

		@Test
		void unobservedUnshareNewPidThenSetnsOfAnotherType_beforeTheFirstChild_isStillUnclear(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.exit(first.application);
			final Process unshared = trace.unobservedUnshareNewPid(trace.preexisting("sandbox", "4201"), CONTAINER);
			final Process otherMounts = trace.setnsMount(unshared, trace.newNamespace());
			final Process init = trace.spawn(otherMounts, "sandbox", "4202", "SIGCHLD", CONTAINER);

			final Expected expected = expect().with(idOf(first), inside(first));
			assertLabels(unnamedNewPidNamespaces ? expected.with(idOf(init, otherMounts), init) : expected, labels());
		}

		@Test
		void unshareByAProcessSeenToCreateInItsOwnNamespace_startsAContainer(){
			// Its creation is not recorded, but its first child shows where its children went before
			final Process daemon = trace.preexisting("daemon", "3700");
			trace.spawn(daemon, "daemon", "3701", "SIGCHLD", HOST);
			final Process unshared = trace.unobservedUnshareNewPid(daemon, CONTAINER);
			final Process init = trace.spawn(unshared, "daemon", "3702", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(init, unshared), init), labels());
		}

		@Test
		void childElsewhereThanTheRecordedStepsTell_isLeft(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process other = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", OTHER_CONTAINER);
			final Process joiner = trace.setnsPid(trace.hostProgram("joiner", 6000), CONTAINER);
			trace.spawn(joiner, "joiner", "6001", "SIGCHLD", OTHER_CONTAINER);
			final Process creator = trace.unshare(trace.hostProgram("creator", 7000), "CLONE_NEWPID", NESTED);
			final Process init = trace.spawn(creator, "creator", "7001", "SIGCHLD", NESTED);
			trace.spawn(creator, "creator", "7002", "SIGCHLD", OTHER_CONTAINER);

			assertLabels(expect().with(idOf(other, lxc), other).with(idOf(init, creator), init), labels());
		}

		@Test
		void firstChildElsewhereThanTheNamedNewNamespace_isLeft(){
			final Process creator = trace.unshare(trace.hostProgram("creator", 7000), "CLONE_NEWPID", CONTAINER);
			final Process child = trace.spawn(creator, "creator", "7001", "SIGCHLD", OTHER_CONTAINER);

			// A module without F7 does not name it, so nothing speaks against the child being its init
			assertLabels(unnamedNewPidNamespaces ? expect().with(idOf(child, creator), child) : expect(), labels());
		}

		@Test
		void mountNamespaceOnHost_isNotAContainer(){
			final Process session = trace.spawn(trace.preexisting("sshd", "700"), "sshd", "7000", "SIGCHLD", HOST);
			final Process privateMounts = trace.unshare(session, "CLONE_NEWNS", null);
			trace.execve(trace.spawn(privateMounts, "sshd", "7001", "SIGCHLD", HOST), "bash");

			assertLabels(expect(), labels());
		}

		@Test
		void emptyGraph_staysEmpty(){
			final Graph output = transform(new Graph());

			assertTrue(output.vertexSet().isEmpty());
			assertTrue(output.edgeSet().isEmpty());
		}

		// ---------------------------------------------------------------------
		// Inits that never call execve: still containers

		@Test
		void initThatNeverCallsExecve_isLabeledAllTheSame(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, null);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void bubblewrapSandbox_itsReaperInitAndTheAppAreLabeled(){
			// flatpak run → bwrap; bwrap's first process in the sandbox forks the app's process and reaps
			final Process bwrap = trace.execve(trace.hostProgram("flatpak", 5300), "bwrap");
			final Process reaper = trace.spawn(bwrap, "bwrap", "5301",
					"CLONE_NEWNS|CLONE_NEWUSER|CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process appProcess = trace.spawn(reaper, "bwrap", "5302", "SIGCHLD", CONTAINER);
			final Process app = trace.execve(appProcess, "gedit");

			assertLabels(expect().with(idOf(reaper, bwrap), reaper, appProcess, app), labels());
		}

		@Test
		void nspawnAsPid2_itsStubInitAndTheCommandAreLabeled(){
			// systemd-nspawn --as-pid2: outer child → inner child (PID 1, stub init) → PID 2 runs the command
			final Process nspawn = trace.hostProgram("systemd-nspawn", 5400);
			final Process outer = trace.spawn(nspawn, "systemd-nspawn", "5401", "CLONE_NEWNS|SIGCHLD", HOST);
			final Process stubInit = trace.spawn(outer, "systemd-nspawn", "5402",
					"CLONE_NEWNS|CLONE_NEWIPC|CLONE_NEWPID|CLONE_NEWUTS|SIGCHLD", CONTAINER);
			final Process command = trace.spawn(stubInit, "systemd-nspawn", "5403", "SIGCHLD", CONTAINER);
			final Process bash = trace.execve(command, "bash");

			assertLabels(expect().with(idOf(stubInit, outer), stubInit, command, bash), labels());
		}

		// ---------------------------------------------------------------------
		// What cannot be positively identified stays as it is

		@Test
		void containerStartedBeforeTracing_isNotLabeled_norWhatIsExecdIntoIt(){
			final Process master = trace.preexisting("nginx", "3000");
			final Process masterJoinedMounts = trace.unobservedStep(master, "setns", CONTAINER, CONTAINER);
			final Process worker = trace.spawn(masterJoinedMounts, "nginx", "3001", "SIGCHLD", CONTAINER);
			trace.execve(worker, "logrotate");
			trace.dockerExec(shim, worker, 4200, "sh");

			assertLabels(expect(), labels());
		}

		@Test
		void processFirstSeenInsideAContainer_isNotLinkedToItsStart_soNotLabeled(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.firstSeen("nginx", "4150", CONTAINER);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void subgraphWithoutAProcesssCreation_leavesThatProcessAndItsDescendantsUnlabeled(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final Process grandchild = trace.spawn(worker, "nginx", "4111", "SIGCHLD", CONTAINER);
			final Graph subgraph = without(trace.graph, trace.edge(worker, run.application));

			final Map<String, String> labels = labelsOf(transform(subgraph));

			assertLabels(expect().with(idOf(run), inside(run)), labels);
			assertNull(labels.get(grandchild.hash));
		}

		@Test
		void subgraphWithoutTheStart_labelsNothing(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);

			assertLabels(expect(), labelsOf(transform(without(trace.graph, trace.edge(run.init, run.stage1Unshared)))));
		}

		@Test
		void subgraphOfProcessesWithoutEdges_labelsNothing(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Graph vertices = new Graph();
			for(final Object process : inside(run)){
				vertices.putVertex(((Process)process).vertex);
			}

			assertLabels(expect(), labelsOf(transform(vertices)));
		}

		@Test
		void childWhoseNamespaceWasNotRead_changesNothingForTheNextOne(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("nsenter", 5000), CONTAINER);
			trace.spawn(joined, "nsenter", "5001", "SIGCHLD", ContainerTrace.UNREADABLE);
			final Process entered = trace.spawn(joined, "nsenter", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{entered})), labels());
		}

		@Test
		void unreadableNamespaceLabels_areNeverContainerProcesses(){
			// Kernel modules without F7 write 4294967295 for a namespace they cannot read
			final Process unreadable = trace.unobservedStep(trace.preexisting("worker", "3200"), "setns",
					ContainerTrace.UNREADABLE, ContainerTrace.UNREADABLE);
			trace.spawn(unreadable, "worker", "3201", "SIGCHLD", ContainerTrace.UNREADABLE);
			// A clone that asked for a new PID namespace, whose child's namespace could not be read
			final Process sandbox = trace.hostProgram("sandbox", 5100);
			trace.spawn(sandbox, "sandbox", "5101", "CLONE_NEWPID|SIGCHLD", ContainerTrace.UNREADABLE);

			assertLabels(expect(), labels());
		}

		@Test
		void killEdges_doNotCarryALabel(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process host = trace.hostProgram("sleep", 5000);
			// In the container's namespace and lifetime, but not linked to its start
			final Process stray = trace.firstSeen("sh", "4150", CONTAINER);
			trace.kill(run.application, host);
			trace.kill(host, run.application);
			trace.kill(run.application, stray);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		// ---------------------------------------------------------------------
		// One ID, several containers

		@Test
		void reusedNamespaceIdAndPids_eachContainerGetsItsOwnId(){
			final Process master = trace.preexisting("nginx", "3000");
			final Process masterJoinedMounts = trace.unobservedStep(master, "setns", CONTAINER, CONTAINER);
			final Process oldWorker = trace.spawn(masterJoinedMounts, "nginx", "3001", "SIGCHLD", CONTAINER);
			trace.exit(oldWorker);
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final DockerExec exec = trace.dockerExec(shim, first.application, 4200, "sh");
			trace.exit(first.application);
			// Same ID and the same host pids again
			final DockerRun second = trace.dockerRun(shim, CONTAINER, 4100, "redis");
			final Process secondWorker = trace.spawn(second.application, "redis", "4110", "SIGCHLD", CONTAINER);
			final DockerExec secondExec = trace.dockerExec(shim, secondWorker, 4200, "sh");

			assertNotEquals(idOf(first), idOf(second));
			// The container that was running before tracing has no recorded start
			assertLabels(expect().with(idOf(first), all(inside(first), inside(exec)))
					.with(idOf(second), all(inside(second), new Object[]{secondWorker}, inside(secondExec))),
					labels());
		}

		@Test
		void pidReusedAfterALostExit_theNextProcessIsNotLabeled(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(first.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final DockerRun second = trace.dockerRun(shim, CONTAINER, 4200, "redis");
			// The exit of the worker and the creation of the next process 4110 were lost: the reporter
			// draws that process's execve as a new version of the worker
			final Process next = trace.execve(worker, "cron");
			final Process ownMounts = trace.unshare(next, "CLONE_NEWNS", null);
			trace.spawn(ownMounts, "cron", "4111", "SIGCHLD", CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, second.application, 4300, "sh");

			assertLabels(expect().with(idOf(first), all(inside(first), new Object[]{worker}))
					.with(idOf(second), all(inside(second), inside(exec))), labels());
		}

		@Test
		void pidReusedAfterALostExit_withoutALaterStart_countsAsTheSameProcess(){
			// A limit in ContainerLabels's Javadoc: this is what a real execve of the worker looks like
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final Process next = trace.execve(worker, "cron");

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, next})), labels());
		}

		@Test
		void pidReusedInAnotherRunningContainer_startsNothingThere(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(first.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			trace.exit(first.application);
			final DockerRun other = trace.dockerRun(shim, OTHER_CONTAINER, 4200, "redis");
			// The next process 4110 is in the other container, and calls unshare for another type
			final Process next = trace.unobservedStep(worker, "unshare", OTHER_CONTAINER, OTHER_CONTAINER);
			trace.spawn(next, "nginx", "4111", "SIGCHLD", OTHER_CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, other.application, 4300, "sh");

			assertLabels(expect().with(idOf(first), all(inside(first), new Object[]{worker}))
					.with(idOf(other), all(inside(other), inside(exec))), labels());
		}

		@Test
		void pidReusedAfterAnUnshareWithoutAChild_startsNothingInARunningContainer(){
			// unshare --pid ended before its first child. The next process with its host pid is in a running
			// container, where it calls unshare for another type
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process tool = trace.unshare(trace.hostProgram("unshare", 5000), "CLONE_NEWPID", OTHER_CONTAINER);
			final Process next = trace.unobservedStep(tool, "unshare", CONTAINER, CONTAINER);
			trace.spawn(next, "nginx", "5001", "SIGCHLD", CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4300, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec))), labels());
		}

		@Test
		void pidReusedByAHostProcessAfterALostExit_itsNamespaceTellsItApart(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final Process child = trace.spawn(worker, "nginx", "4111", "SIGCHLD", CONTAINER);
			trace.unobservedStep(worker, "unshare", HOST, HOST);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, child})), labels());
		}

		@Test
		void entryAfterTheInitsExit_isLeft(){
			// The start of a second container with the ID is missing, so the exec entered an unknown one
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(first.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			trace.exit(first.application);
			trace.dockerExec(shim, first.application, 4200, "sh");

			assertLabels(expect().with(idOf(first), all(inside(first), new Object[]{worker})), labels());
		}

		@Test
		void entryInTheMillisecondOfTheInitsExit_isLabeled(){
			// A vfork's record has the time of the call, but the event id of its return
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process joined = trace.setnsPid(trace.hostProgram("nsenter", 5000), CONTAINER);
			trace.exit(run.application);
			final Process entered = trace.sameMillisecond().spawn(joined, "nsenter", "5001",
					"CLONE_VM|CLONE_VFORK|SIGCHLD", CONTAINER);
			trace.spawn(joined, "nsenter", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{entered})), labels());
		}

		@Test
		void whatTheContainersProcessesDoAfterTheInitsExit_isLabeled(){
			// They run until the kernel ends them, shortly after
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final Process worker = trace.spawn(run.application, "sh", "4110", "SIGCHLD", CONTAINER);
			final Process other = trace.spawn(run.application, "sh", "4111", "SIGCHLD", CONTAINER);
			trace.exit(run.application);
			final Process child = trace.spawn(worker, "sh", "4112", "SIGCHLD", CONTAINER);
			final Process program = trace.execve(other, "date");

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, other, child, program})),
					labels());
		}

		@Test
		void creatorsLaterChild_afterAnotherContainerTookTheId_isLeft(){
			// The creator holds its namespace, so the ID cannot have been given again: something is missing
			final Process creator = trace.unshare(trace.hostProgram("daemon", 5000), "CLONE_NEWPID", CONTAINER);
			final Process first = trace.spawn(creator, "daemon", "5001", "SIGCHLD", CONTAINER);
			final DockerRun second = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.spawn(creator, "daemon", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(first, creator), first).with(idOf(second), inside(second)), labels());
		}

		@Test
		void creatorsLaterChild_isLabeled_alsoIfAnotherUnshareMakesTheIdUnclear(){
			final Process creator = trace.unshare(trace.hostProgram("daemon", 5000), "CLONE_NEWPID", CONTAINER);
			final Process first = trace.spawn(creator, "daemon", "5001", "SIGCHLD", CONTAINER);
			trace.unobservedStep(trace.preexisting("sandbox", "4201"), "unshare", HOST, CONTAINER);
			final Process second = trace.spawn(creator, "daemon", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(first, creator), first, second), labels());
		}

		@Test
		void laterChildOfACreatorWhoseUnshareIsMissing_isLeft_alsoAfterASetnsForAnotherType(){
			// The end of an earlier container with the ID is not recorded
			final DockerRun earlier = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process creator = trace.hostProgram("sandbox", 5000);
			trace.spawn(creator, "sandbox", "5001", "SIGCHLD", CONTAINER);
			final Process otherMounts = trace.unobservedStep(creator, "setns", HOST, CONTAINER);
			trace.spawn(otherMounts, "sandbox", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(earlier), inside(earlier)), labels());
		}

		@Test
		void entryAfterAnExitThatWasNotRecorded_getsTheEarlierContainersLabel(){
			// A limit in ContainerLabels's Javadoc: nothing tells that the exec entered another container
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final DockerExec exec = trace.dockerExec(shim, first.application, 4200, "sh");

			assertLabels(expect().with(idOf(first), all(inside(first), inside(exec))), labels());
		}

		@Test
		void userChangeNoticedAtTheExit_isNotSomethingAfterIt(){
			// The reporter draws the update for the exit's own event, so with the same time and event id.
			// Several containers, so that it holds whatever the edges' hashes are
			final Expected expected = expect();
			for(int i = 0; i < 12; i++){
				final DockerRun run = trace.dockerRun(shim, "40265330" + (10 + i), 4100 + 10 * i, "nginx");
				final Process version = trace.exitNoticingAnotherUser(run.application, "1000");
				trace.dockerExec(shim, run.application, 5100 + 10 * i, "sh");
				expected.with(idOf(run), all(inside(run), new Object[]{version}));
			}

			assertLabels(expected, labels());
		}

		@Test
		void exitOfAThreadOfTheInit_doesNotEndTheContainer(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "mongod");
			final Process thread = trace.spawn(run.application, "mongod", "4110", "CLONE_VM|CLONE_THREAD", CONTAINER);
			trace.exit(run.application); // audit records name the process
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");
			// A thread's clone may have SIGCHLD too, and the reporter then writes it as fork
			final DockerRun other = trace.dockerRun(shim, OTHER_CONTAINER, 4300, "mongod");
			final Process forked = trace.spawn(other.application, "mongod", "4310", "CLONE_VM|CLONE_THREAD|SIGCHLD",
					OTHER_CONTAINER);
			trace.exit(other.application);
			trace.exit(other.application); // of the process or of another thread
			final DockerExec otherExec = trace.dockerExec(shim, other.application, 4400, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec), new Object[]{thread}))
					.with(idOf(other), all(inside(other), inside(otherExec), new Object[]{forked})), labels());
		}

		@Test
		void exitOfAThreadBeforeAnExecve_leavesTheLaterExitToTheProcess(){
			// The execve ends the other threads, so the exit after it is the process's
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "java");
			final Process thread = trace.spawn(run.application, "java", "4110", "CLONE_VM|CLONE_THREAD", CONTAINER);
			final Process shell = trace.execve(run.application, "sh");
			trace.exit(shell);
			trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{thread, shell})), labels());
		}

		@Test
		void exitOfAnUnrecordedThreadOfTheInit_doesNotEndTheContainer_ifTheInitWritesAFile(){
			// Without F9, threads created with clone3 are not recorded
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "mongod");
			trace.exit(run.application);
			trace.writes(run.application, "/data/journal");
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec))), labels());
		}

		@Test
		void exitOfAnUnrecordedThreadOfTheInit_doesNotEndTheContainer_ifTheInitCreatesAProcess(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "mongod");
			trace.exit(run.application);
			final Process worker = trace.spawn(run.application, "mongod", "4110", "SIGCHLD", CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec), new Object[]{worker})), labels());
		}

		@Test
		void exitOfAnUnrecordedThreadOfTheInit_doesNotEndTheContainer_ifTheInitKillsAProcessInThatMillisecond(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "mongod");
			trace.exit(run.application);
			trace.sameMillisecond().kill(run.application, run.thread);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec))), labels());
		}

		@Test
		void exitOfAnUnrecordedThreadOfTheInit_doesNotEndTheContainer_ifTheReporterSeesTheInitAgain(){
			// Without F11, the reporter forgets the process at the exit, and sees it again as a new one
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "mongod");
			trace.exit(run.application);
			trace.writes(trace.preexisting("mongod", run.application.pid), "/data/journal");
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec))), labels());
		}

		@Test
		void exitOfAnotherProcessOfTheContainer_doesNotEndIt(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			trace.exit(worker);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4200, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec), new Object[]{worker})), labels());
		}

		@Test
		void dockerExecWhoseSetnsAreMissing_countsAsAStart(){
			// A limit in ContainerLabels's Javadoc. docker exec calls setns for each namespace type and then
			// unshare for none, whose version names the container's namespace as if the unshare had created it
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process stage1 = trace.spawn(trace.hostProgram("runc", 4200), "runc:[0:PARENT]", "4201",
					"CLONE_PARENT|SIGCHLD", HOST);
			final Process unshared = trace.unobservedStep(stage1, "unshare", HOST, CONTAINER);
			final Process entered = trace.spawn(unshared, "runc:[1:CHILD]", "4202", "CLONE_PARENT|SIGCHLD", CONTAINER);
			trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), inside(run)).with(idOf(entered, unshared), entered), labels());
		}

		@Test
		void nsenterAfterAnUnshareWhoseSetnsIsMissing_countsAsAStart_ifTheUnshareDoesNotNameTheNamespace(){
			// unshare --pid nsenter --no-fork --pid ...: without F7, the same limit. With it, the child is not
			// in the namespace that the unshare made
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process tool = trace.unshare(trace.hostProgram("unshare", 5000), "CLONE_NEWPID", OTHER_CONTAINER);
			final Process entered = trace.spawn(tool, "nsenter", "5001", "SIGCHLD", CONTAINER);
			final Expected expected = expect().with(idOf(run), inside(run));

			assertLabels(unnamedNewPidNamespaces ? expected.with(idOf(entered, tool), entered) : expected, labels());
		}

		@Test
		void startOfTheNextContainer_makesTheIdClearAgain(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.unobservedStep(trace.preexisting("sandbox", "4201"), "unshare", HOST, CONTAINER);
			trace.exit(first.application);
			final DockerRun second = trace.dockerRun(shim, CONTAINER, 4300, "redis");
			final DockerExec exec = trace.dockerExec(shim, second.application, 4400, "sh");

			assertLabels(expect().with(idOf(first), inside(first))
					.with(idOf(second), all(inside(second), inside(exec))), labels());
		}

		@Test
		void unclearUnshare_leavesLaterEntries_butNotTheContainersOwnProcesses(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			trace.unobservedStep(trace.preexisting("sandbox", "4201"), "unshare", HOST, CONTAINER);
			trace.dockerExec(shim, run.application, 4300, "sh");
			final Process program = trace.execve(worker, "logrotate");

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{worker, program})), labels());
		}

		@Test
		void childOfTheProcessWhoseUnshareWasUnclear_isLeft_alsoAfterTheNextStart(){
			final Process sandbox = trace.unobservedStep(trace.preexisting("sandbox", "4001"), "unshare", HOST, CONTAINER);
			final Process otherMounts = trace.setnsMount(sandbox, trace.newNamespace());
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.spawn(otherMounts, "sandbox", "4002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void setnsByAnUnobservedProcess_doesNotMakeLaterEntriesUnclear(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.unobservedStep(trace.preexisting("nsenter", "4201"), "setns", HOST, CONTAINER);
			final DockerExec exec = trace.dockerExec(shim, run.application, 4300, "sh");

			assertLabels(expect().with(idOf(run), all(inside(run), inside(exec))), labels());
		}

		@Test
		void creatorWhoseSetnsBackIsMissing_afterTheFirstContainersEnd_isLeft(){
			// A daemon that creates one container after another, with the same ID
			final Process created = trace.unshare(trace.hostProgram("daemon", 5000), "CLONE_NEWPID", CONTAINER);
			final Process first = trace.spawn(created, "daemon", "5001", "SIGCHLD", CONTAINER);
			trace.exit(first);
			final Process again = trace.unobservedUnshareNewPid(created, CONTAINER);
			trace.spawn(again, "daemon", "5002", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(first, created), first), labels());
		}

		@Test
		void eventNumbersThatStartAgainAfterAReboot_comeAfterTheEarlierOnes(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			trace.eventIdsAfter(10);
			final DockerRun second = trace.dockerRun(shim, CONTAINER, 4200, "redis");
			final DockerExec exec = trace.dockerExec(shim, second.application, 4300, "sh");

			assertLabels(expect().with(idOf(first), inside(first))
					.with(idOf(second), all(inside(second), inside(exec))), labels());
		}

		@Test
		void eventsOfOneMillisecond_areInTheOrderOfTheirNumbers(){
			// "9999" is after "10001" as a string
			final Process tool = trace.hostProgram("sandbox", 5000);
			trace.eventIdsAfter(9997);
			final Process unshared = trace.unshare(tool, "CLONE_NEWPID", CONTAINER);
			final Process init = trace.sameMillisecond().spawn(unshared, "sandbox", "5001", "SIGCHLD", CONTAINER);
			final Process second = trace.sameMillisecond().spawn(unshared, "sandbox", "5002", "SIGCHLD", CONTAINER);

			assertEquals(init.time, second.time);
			assertLabels(expect().with(idOf(init, unshared), init, second), labels());
		}

		@Test
		void reusedNamespaceId_startedInTwoWays_eachContainerGetsItsOwnEntries(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final DockerExec firstExec = trace.dockerExec(shim, first.application, 4200, "sh");
			trace.exit(first.application);
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process second = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final DockerExec secondExec = trace.dockerExec(shim, second, 4300, "sh");

			assertLabels(expect().with(idOf(first), all(inside(first), inside(firstExec)))
					.with(idOf(second, lxc), all(new Object[]{second}, inside(secondExec))), labels());
		}

		@Test
		void processCreatedInTheMillisecondOfTheNextStart_staysInItsContainer(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process first = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process tool = trace.setnsPid(trace.hostProgram("nsenter", 6000), CONTAINER);
			final Process child = trace.spawn(first, "lxc-start", "5002", "SIGCHLD", CONTAINER);
			final Process entered = trace.sameMillisecond().spawn(tool, "nsenter", "6001", "SIGCHLD", CONTAINER);
			final Process second = trace.sameMillisecond().spawn(lxc, "lxc-start", "5003", "CLONE_NEWPID|SIGCHLD", CONTAINER);

			assertEquals(child.time, second.time);
			assertLabels(expect().with(idOf(first, lxc), first, child, entered).with(idOf(second, lxc), second), labels());
		}

		// ---------------------------------------------------------------------
		// Containers started inside containers

		final class Nesting{
			final DockerRun outer, sibling;
			final Process forked, tool, toolUnshared, nestedInit, nestedShell;
			final Process nestedForked, deeperTool, deeperUnshared, deeperInit, deeperShell;

			Nesting(){
				outer = trace.dockerRun(shim, CONTAINER, 4100, "bash");
				forked = trace.spawn(outer.application, "bash", "4120", "SIGCHLD", CONTAINER);
				tool = trace.execve(forked, "unshare");
				toolUnshared = trace.unshare(tool, "CLONE_NEWNS|CLONE_NEWPID", NESTED);
				nestedInit = trace.spawn(toolUnshared, "unshare", "4121", "SIGCHLD", NESTED);
				nestedShell = trace.execve(nestedInit, "bash");
				nestedForked = trace.spawn(nestedShell, "bash", "4122", "SIGCHLD", NESTED);
				deeperTool = trace.execve(nestedForked, "unshare");
				deeperUnshared = trace.unshare(deeperTool, "CLONE_NEWPID", DEEPER);
				deeperInit = trace.spawn(deeperUnshared, "unshare", "4123", "SIGCHLD", DEEPER);
				deeperShell = trace.execve(deeperInit, "sh");
				sibling = trace.dockerRun(shim, OTHER_CONTAINER, 4300, "redis");
			}

			Expected labels(){
				return expect()
						.with(idOf(outer), all(inside(outer), new Object[]{forked, tool, toolUnshared}))
						.with(idOf(nestedInit, toolUnshared),
								nestedInit, nestedShell, nestedForked, deeperTool, deeperUnshared)
						.with(idOf(deeperInit, deeperUnshared), deeperInit, deeperShell)
						.with(idOf(sibling), inside(sibling));
			}
		}

		@Test
		void nestedContainers_eachProcessGetsItsInnermostContainer(){
			final Nesting nesting = new Nesting();

			assertLabels(nesting.labels(), labels());
		}

		@Test
		void creatorOfANestedContainerComingBack_createsInTheOuterOneAgain(){
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process outer = trace.spawn(lxc, "lxc-start", "5001", "CLONE_NEWPID|SIGCHLD", CONTAINER);
			final Process unshared = trace.unshare(outer, "CLONE_NEWPID", NESTED);
			final Process nested = trace.spawn(unshared, "lxc-start", "5002", "SIGCHLD", NESTED);
			final Process back = trace.setnsPid(unshared, CONTAINER);
			final Process after = trace.spawn(back, "lxc-start", "5003", "SIGCHLD", CONTAINER);

			assertLabels(expect().with(idOf(outer, lxc), outer, unshared, back, after)
					.with(idOf(nested, unshared), nested), labels());
		}

		@Test
		void nestedContainer_inAReusedOuterId_belongsToTheOuterThatStartedIt(){
			// The outer ID is reused; only the second outer container starts a nested one
			final DockerRun firstOuter = trace.dockerRun(shim, CONTAINER, 4100, "bash");
			trace.exit(firstOuter.application);
			final Nesting nesting = new Nesting();

			final Expected expected = nesting.labels().with(idOf(firstOuter), inside(firstOuter));
			assertLabels(expected, labels());
			assertNotEquals(idOf(firstOuter), idOf(nesting.outer));
		}

		// ---------------------------------------------------------------------
		// Artifacts

		@Test
		void socketOfOneContainer_inItsNetNamespace_getsItsLabel(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			final AbstractVertex socket = trace.connects(run.application, "93.184.216.34", run.application.netNamespace);

			assertLabels(expect().with(idOf(run), all(inside(run), new Object[]{socket})), labels());
		}

		@Test
		void socketOfOneContainer_usedByTwoOfItsProcesses_getsItsLabel(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final Process worker = trace.spawn(run.application, "nginx", "4110", "SIGCHLD", CONTAINER);
			final AbstractVertex socket = trace.connects(run.application, "10.0.0.2", run.application.netNamespace);
			trace.receives(worker, socket);

			assertEquals(idOf(run), labels().get(hash(socket)));
		}

		@Test
		void socketWithoutANetNamespace_isLeft(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			final AbstractVertex socket = trace.connects(run.application, "93.184.216.34", null);

			assertNull(labels().get(hash(socket)));
		}

		@Test
		void socketInAnotherNetNamespace_isLeft(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			final AbstractVertex socket = trace.connects(run.application, "93.184.216.34", ContainerTrace.HOST_NET);

			assertNull(labels().get(hash(socket)));
		}

		@Test
		void socketAlsoUsedByAHostProcessInTheSameNetNamespace_isLeft(){
			// A matching namespace alone is not enough: nsenter --net puts a host process in it
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractVertex socket = trace.connects(run.application, "10.0.0.2", run.application.netNamespace);
			final Process debugger = trace.setnsOthers(trace.hostProgram("tcpdump", 5000), run.application);
			trace.receives(debugger, socket);

			assertNull(labels().get(hash(socket)));
		}

		@Test
		void socketSharedByTwoContainersInOneNetNamespace_isLeft(){
			// Containers of a pod share a net namespace
			final DockerRun pause = trace.dockerRun(shim, CONTAINER, 4100, "pause");
			final DockerRun app = trace.dockerRun(shim, OTHER_CONTAINER, 4200, "app");
			final Process appInPodNet = trace.setnsOthers(app.application, pause.application);
			final AbstractVertex socket = trace.connects(pause.application, "10.0.0.2", pause.application.netNamespace);
			trace.receives(appInPodNet, socket);

			final Map<String, String> labels = labels();
			assertNull(labels.get(hash(socket)));
			assertEquals(idOf(app), labels.get(appInPodNet.hash));
		}

		@Test
		void socketsAlsoUsedByAnUnlabeledProcessOfTheNamespace_areLeft(){
			// Several, so that the unlabeled process comes first for some, whatever the order
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			for(int i = 0; i < 16; i++){
				final AbstractVertex socket = trace.connects(run.application, "10.0.0." + i, run.application.netNamespace);
				trace.receives(trace.seenInNamespacesOf(run.application, "nginx", String.valueOf(4150 + i)), socket);
			}

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void socketAlsoConnectedToALabeledCopyOfItsProcess_getsItsLabel(){
			// In $base after a transform of a subgraph that had only some of the socket's edges
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractVertex socket = trace.connects(run.application, "10.0.0.2", run.application.netNamespace);
			final AbstractVertex copy = new Vertex();
			copy.addAnnotations(run.application.vertex.getCopyOfAnnotations());
			copy.addAnnotation(ContainerLabels.CONTAINER_ID, idOf(run));
			trace.graph.putVertex(copy);
			final AbstractEdge used = new Edge(copy, socket);
			used.addAnnotation(OPMConstants.TYPE, OPMConstants.USED);
			trace.graph.putEdge(used);

			assertEquals(idOf(run), labels().get(hash(socket)));
		}

		@Test
		void socketThatHasALabel_keepsIt(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractVertex socket = trace.connects(run.application, "10.0.0.2", run.application.netNamespace);
			final AbstractVertex labeled = new Vertex();
			labeled.addAnnotations(socket.getCopyOfAnnotations());
			labeled.addAnnotation(ContainerLabels.CONTAINER_ID, "earlier");
			trace.graph.putVertex(labeled);
			trace.receives(run.application, labeled);

			final Graph output = transform(trace.graph);

			int kept = 0;
			for(final AbstractVertex vertex : output.vertexSet()){
				kept += "earlier".equals(vertex.getAnnotation(ContainerLabels.CONTAINER_ID)) ? 1 : 0;
			}
			assertEquals(1, kept);
		}

		@Test
		void socketAlsoConnectedToAVertexThatWasNotExported_isLeft(){
			// As QuickGrail exports an edge whose endpoint is missing from the graph's vertex set: a vertex
			// with only its hash, of type `Vertex`, so it may be a process of another container
			assertSocketIsLeftNextTo(new Vertex(HashHelper.defaultInstance.hashToHexString("not exported")));
		}

		@Test
		void socketAlsoConnectedToAVertexWithoutAType_isLeft(){
			final AbstractVertex untyped = new Vertex();
			untyped.addAnnotation(OPMConstants.PROCESS_PID, "5000");
			untyped.removeAnnotation(OPMConstants.TYPE);
			assertNull(untyped.type());
			assertSocketIsLeftNextTo(untyped);
		}

		private void assertSocketIsLeftNextTo(final AbstractVertex other){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractVertex socket = trace.connects(run.application, "10.0.0.2", run.application.netNamespace);
			final AbstractEdge used = new Edge(other, socket);
			used.addAnnotation(OPMConstants.TYPE, OPMConstants.USED);
			trace.graph.putEdge(used);

			assertLabels(expect().with(idOf(run), inside(run)), labels());
		}

		@Test
		void socketOfAContainerStartedBeforeTracing_isLeft(){
			final Process master = trace.preexisting("nginx", "3000");
			final Process masterJoined = trace.unobservedStep(master, "setns", CONTAINER, CONTAINER);
			final AbstractVertex socket = trace.connects(masterJoined, "10.0.0.2", masterJoined.netNamespace);

			assertNull(labels().get(hash(socket)));
		}

		@Test
		void systemVMessageQueueOfOneContainer_getsItsLabel(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "postgres");
			final Process worker = trace.spawn(run.application, "postgres", "4110", "SIGCHLD", CONTAINER);
			final AbstractVertex queue = trace.systemV(run.application, OPMConstants.SUBTYPE_SYSV_MSG_Q, "5",
					run.application.ipcNamespace);
			trace.reads(worker, queue);

			assertEquals(idOf(run), labels().get(hash(queue)));
		}

		@Test
		void systemVSharedMemoryOfOneContainer_getsItsLabel(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "postgres");
			final AbstractVertex memory = trace.systemV(run.application, OPMConstants.SUBTYPE_SYSV_SHARED_MEMORY, "7",
					run.application.ipcNamespace);

			assertEquals(idOf(run), labels().get(memory.bigHashCode()));
		}

		@Test
		void systemVSharedMemoryOfTwoContainersInOneIpcNamespace_isLeft(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "postgres");
			final DockerRun second = trace.dockerRun(shim, OTHER_CONTAINER, 4200, "reader");
			final Process secondInIpc = trace.setnsOthers(second.application, first.application);
			final AbstractVertex memory = trace.systemV(first.application, OPMConstants.SUBTYPE_SYSV_SHARED_MEMORY,
					"7", first.application.ipcNamespace);
			trace.reads(secondInIpc, memory);

			assertNull(labels().get(hash(memory)));
		}

		@Test
		void systemVObjectWithAnotherIpcNamespace_isLeft(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "postgres");
			final AbstractVertex memory = trace.systemV(run.application, OPMConstants.SUBTYPE_SYSV_SHARED_MEMORY,
					"7", ContainerTrace.HOST_IPC);

			assertNull(labels().get(hash(memory)));
		}

		@Test
		void filesAreNeverLabeled(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "nginx");
			final AbstractVertex log = trace.writes(run.application, "/var/log/nginx/access.log");

			assertNull(labels().get(hash(log)));
		}

		// ---------------------------------------------------------------------
		// The output

		@Test
		void output_isACopyOfTheWholeInputWithTheLabelAdded(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			trace.connects(run.application, "93.184.216.34", run.application.netNamespace);
			trace.writes(run.application, "/tmp/index.html");
			trace.dockerRun(shim, OTHER_CONTAINER, 4200, "redis");
			final Map<String, Map<String, String>> inputVertices = annotationsByHash(trace.graph);
			final int inputEdges = trace.graph.edgeSet().size();

			final Graph output = transform(trace.graph);

			// The input is unchanged
			assertEquals(inputVertices, annotationsByHash(trace.graph));
			assertEquals(inputEdges, trace.graph.edgeSet().size());
			// Every vertex is copied, with container_id added to those labeled
			final Map<String, String> labels = labelsOf(output);
			assertEquals(inputVertices.size(), output.vertexSet().size());
			for(final AbstractVertex vertex : output.vertexSet()){
				final Map<String, String> annotations = vertex.getCopyOfAnnotations();
				final String label = annotations.remove(ContainerLabels.CONTAINER_ID);
				final String original = originalHash(vertex);
				assertEquals(inputVertices.get(original), annotations);
				assertEquals(label == null, !labels.containsKey(original));
				if(label == null){
					assertEquals(original, vertex.bigHashCode(), "an unlabeled vertex keeps its hash");
				}
			}
			// Every edge is copied, with its annotations, between the copies of its endpoints
			assertEquals(inputEdges, output.edgeSet().size());
			final Map<String, Integer> inputEdgeKeys = edgeKeys(trace.graph);
			assertEquals(inputEdgeKeys, edgeKeys(output));
			// An edge between unlabeled vertices keeps its hash
			final Set<String> outputEdgeHashes = new HashSet<String>();
			for(final AbstractEdge edge : output.edgeSet()){
				outputEdgeHashes.add(edge.bigHashCode());
			}
			for(final AbstractEdge edge : trace.graph.edgeSet()){
				if(!labels.containsKey(edge.getChildVertex().bigHashCode())
						&& !labels.containsKey(edge.getParentVertex().bigHashCode())){
					assertTrue(outputEdgeHashes.contains(edge.bigHashCode()), edge.toString());
				}
			}
		}

		@Test
		void output_ofAGraphAsQuickGrailExportsIt_keepsTheStoredHashesOfWhatIsNotLabeled(){
			// QuickGrail exports vertices and edges with the hashes the storage holds
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			trace.connects(run.application, "93.184.216.34", run.application.netNamespace);
			trace.writes(run.application, "/tmp/index.html");
			final Map<String, String> storedHashes = new HashMap<String, String>();
			final Graph exported = asExported(trace.graph, storedHashes);

			final Graph output = transform(exported);

			final Map<String, String> labels = labelsOf(output);
			assertEquals(labelsOf(transform(trace.graph)), labels);
			for(final AbstractVertex vertex : output.vertexSet()){
				final String stored = storedHashes.get(originalHash(vertex));
				if(labels.containsKey(originalHash(vertex))){
					assertNotEquals(stored, vertex.bigHashCode(), "a labeled vertex is a new vertex");
				}else{
					assertEquals(stored, vertex.bigHashCode(), "an unlabeled vertex keeps its stored hash");
				}
			}
			for(final AbstractEdge edge : output.edgeSet()){
				final boolean toALabeledVertex = edge.getChildVertex().getAnnotation(ContainerLabels.CONTAINER_ID) != null
						|| edge.getParentVertex().getAnnotation(ContainerLabels.CONTAINER_ID) != null;
				assertEquals(!toALabeledVertex, storedHashes.containsValue(edge.bigHashCode()), edge.toString());
			}
		}

		@Test
		void edgeWithoutAnEndpoint_isCopied(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "sh");
			final String id = idOf(run);
			final AbstractEdge dangling = new Edge(null, run.application.vertex);
			dangling.addAnnotation(OPMConstants.TYPE, OPMConstants.WAS_TRIGGERED_BY);
			trace.graph.putEdge(dangling);

			final Graph output = transform(trace.graph);

			assertLabels(expect().with(id, inside(run)), labelsOf(output));
			assertEquals(trace.graph.edgeSet().size(), output.edgeSet().size());
		}

		@Test
		void output_transformedAgain_isTheSame(){
			final DockerRun run = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			trace.connects(run.application, "93.184.216.34", run.application.netNamespace);
			trace.dockerExec(shim, run.application, 4200, "sh");
			final Graph once = transform(trace.graph);

			assertTrue(transform(once).equals(once));
		}

		@Test
		void inputWithItsLabeledCopy_asQuickGrailStoresIt_givesTheSameLabelsAndNothingNew(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			trace.connects(first.application, "93.184.216.34", first.application.netNamespace);
			trace.exit(first.application);
			trace.dockerRun(shim, CONTAINER, 4300, "redis");
			// A clone(CLONE_NEWPID) start: its labeled copy is a second start at the same instant
			final Process lxc = trace.hostProgram("lxc-start", 5000);
			final Process init = trace.execve(trace.spawn(lxc, "lxc-start", "5001",
					"CLONE_NEWNS|CLONE_NEWPID|CLONE_NEWNET|SIGCHLD", OTHER_CONTAINER), "init");
			trace.spawn(init, "init", "5002", "SIGCHLD", OTHER_CONTAINER);
			final Graph once = transform(trace.graph);
			final Graph base = new Graph();
			base.union(trace.graph);
			base.union(once);

			final Graph again = transform(base);

			assertEquals(new TreeMap<String, String>(), difference(once, again));
			assertEquals(once.edgeSet(), again.edgeSet());
		}

		@Test
		void output_doesNotDependOnTheOrderOfTheInput(){
			final DockerRun first = trace.dockerRun(shim, CONTAINER, 4100, "wget");
			trace.connects(first.application, "93.184.216.34", first.application.netNamespace);
			trace.dockerExec(shim, first.application, 4200, "sh");
			trace.exit(first.application);
			trace.dockerRun(shim, CONTAINER, 4300, "wget");
			final Process sandbox = trace.hostProgram("sandbox", 6000);
			final Process unshared = trace.unshare(sandbox, "CLONE_NEWPID", OTHER_CONTAINER);
			trace.spawn(unshared, "sandbox", "6001", "SIGCHLD", OTHER_CONTAINER);
			trace.sameMillisecond().spawn(unshared, "sandbox", "6002", "SIGCHLD", OTHER_CONTAINER);
			// An unshare and a setns with one time and event id: the last of them tells where the child went
			final Process tool = trace.hostProgram("tool", 6100);
			trace.eventIdsAfter(9000);
			final Process created = trace.unshare(tool, "CLONE_NEWPID", DEEPER);
			trace.eventIdsAfter(9000);
			final Process joined = trace.sameMillisecond().setnsPid(created, CONTAINER);
			trace.spawn(joined, "tool", "6101", "SIGCHLD", CONTAINER);
			// A process with two creations, which put it in two namespaces: its child started a container in only
			// one of these cases
			final Process twice = trace.spawn(sandbox, "sandbox", "6010", "SIGCHLD", NESTED);
			final Process elsewhere = trace.unobservedStep(twice, "setns", DEEPER, DEEPER);
			trace.alsoCreatedBy(elsewhere, first.application);
			trace.spawn(elsewhere, "sandbox", "6011", "CLONE_NEWPID|SIGCHLD", DEEPER);
			final List<AbstractVertex> vertices = new ArrayList<AbstractVertex>(trace.graph.vertexSet());
			final List<AbstractEdge> edges = new ArrayList<AbstractEdge>(trace.graph.edgeSet());
			Collections.reverse(vertices);
			Collections.reverse(edges);
			final Graph reversed = new Graph();
			for(final AbstractVertex vertex : vertices){
				reversed.putVertex(vertex);
			}
			for(final AbstractEdge edge : edges){
				reversed.putEdge(edge);
			}

			final Graph output = transform(trace.graph);

			assertTrue(transform(trace.graph).equals(output));
			assertTrue(transform(reversed).equals(output));
		}
	}

	////////////////////////////////////////////////////////////////////////////
	// Shared helpers

	static Graph transform(final Graph input){
		final ContainerLabels transformer = new ContainerLabels();
		assertTrue(transformer.initialize(ContainerLabels.ARGUMENT_HOST_PID_NAMESPACE + "=" + HOST));
		return transformer.transform(input);
	}

	/** The vertices in only one of the graphs: hash to "only in first/second: annotations". */
	static Map<String, String> difference(final Graph first, final Graph second){
		final Map<String, String> result = new TreeMap<String, String>();
		for(final AbstractVertex vertex : first.vertexSet()){
			if(!second.vertexSet().contains(vertex)){
				result.put(vertex.bigHashCode(), "only in first: " + vertex.getCopyOfAnnotations());
			}
		}
		for(final AbstractVertex vertex : second.vertexSet()){
			if(!first.vertexSet().contains(vertex)){
				result.put(vertex.bigHashCode(), "only in second: " + vertex.getCopyOfAnnotations());
			}
		}
		return result;
	}

	/** Original vertex hash (without container_id) to the container_id the output gives it. */
	static Map<String, String> labelsOf(final Graph output){
		final Map<String, String> labels = new HashMap<String, String>();
		for(final AbstractVertex vertex : output.vertexSet()){
			final String label = vertex.getAnnotation(ContainerLabels.CONTAINER_ID);
			if(label != null){
				labels.put(originalHash(vertex), label);
			}
		}
		return labels;
	}

	static String originalHash(final AbstractVertex vertex){
		final Vertex original = new Vertex();
		original.addAnnotations(vertex.getCopyOfAnnotations());
		original.removeAnnotation(ContainerLabels.CONTAINER_ID);
		return original.bigHashCode();
	}

	static String hash(final Object vertex){
		if(vertex instanceof Process){
			return ((Process)vertex).hash;
		}
		return ((AbstractVertex)vertex).bigHashCode();
	}

	static Graph without(final Graph graph, final AbstractEdge removed){
		final Graph result = new Graph();
		result.vertexSet().addAll(graph.vertexSet());
		for(final AbstractEdge edge : graph.edgeSet()){
			if(!edge.equals(removed)){
				result.putEdge(edge);
			}
		}
		return result;
	}

	/**
	 * The graph as QuickGrail exports it: each vertex and edge with the hash the storage
	 * holds, here one other than the hash of its annotations. `storedHashes` gets each
	 * vertex's stored hash under its own hash, and each edge's under "edge " and its own.
	 */
	static Graph asExported(final Graph graph, final Map<String, String> storedHashes){
		final Map<String, AbstractVertex> exported = new HashMap<String, AbstractVertex>();
		final Graph result = new Graph();
		for(final AbstractVertex vertex : graph.vertexSet()){
			final AbstractVertex copy = new Vertex(HashHelper.defaultInstance.hashToHexString("stored " + vertex.bigHashCode()));
			copy.addAnnotations(vertex.getCopyOfAnnotations());
			exported.put(vertex.bigHashCode(), copy);
			storedHashes.put(vertex.bigHashCode(), copy.bigHashCode());
			result.putVertex(copy);
		}
		for(final AbstractEdge edge : graph.edgeSet()){
			final AbstractEdge copy = new Edge(HashHelper.defaultInstance.hashToHexString("stored " + edge.bigHashCode()),
					exported.get(edge.getChildVertex().bigHashCode()), exported.get(edge.getParentVertex().bigHashCode()));
			copy.addAnnotations(edge.getCopyOfAnnotations());
			storedHashes.put("edge " + edge.bigHashCode(), copy.bigHashCode());
			result.putEdge(copy);
		}
		return result;
	}

	static Map<String, Map<String, String>> annotationsByHash(final Graph graph){
		final Map<String, Map<String, String>> result = new HashMap<String, Map<String, String>>();
		for(final AbstractVertex vertex : graph.vertexSet()){
			result.put(vertex.bigHashCode(), vertex.getCopyOfAnnotations());
		}
		return result;
	}

	/** Each edge as (original child hash, annotations, original parent hash), counted. */
	static Map<String, Integer> edgeKeys(final Graph graph){
		final Map<String, Integer> keys = new TreeMap<String, Integer>();
		for(final AbstractEdge edge : graph.edgeSet()){
			final String key = originalHash(edge.getChildVertex()) + " " + edge.getCopyOfAnnotations() + " "
					+ originalHash(edge.getParentVertex());
			final Integer count = keys.get(key);
			keys.put(key, count == null ? 1 : count + 1);
		}
		return keys;
	}

	static AbstractQueryEnvironment environment(){
		return new AbstractQueryEnvironment("spade_base_graph"){
			@Override public void doGarbageCollection(){}
			@Override public void createSymbolStorageIfNotPresent(){}
			@Override public void deleteSymbolStorageIfPresent(){}
			@Override public int readIdCount(){ return 0; }
			@Override public Map<String, spade.query.quickgrail.entities.Graph> readGraphSymbols(){
				return new HashMap<String, spade.query.quickgrail.entities.Graph>(); }
			@Override public void readRemoteSymbols(spade.query.quickgrail.entities.Graph graph){}
			@Override public Map<String, String> readMetadataSymbols(){ return new HashMap<String, String>(); }
			@Override public Map<String, String> readPredicateSymbols(){ return new HashMap<String, String>(); }
			@Override public void saveIdCounter(int idCounter){}
			@Override public void saveGraphSymbol(String symbol, String graphName, boolean symbolNameWasPresent){}
			@Override public void saveRemoteSymbol(spade.query.quickgrail.entities.Graph graph,
					spade.query.quickgrail.entities.Graph.Remote remote){}
			@Override public void saveMetadataSymbol(String symbol, String metadataName, boolean symbolNameWasPresent){}
			@Override public void savePredicateSymbol(String symbol, String predicate, boolean symbolNameWasPresent){}
			@Override public void deleteGraphSymbol(String symbol){}
			@Override public void deleteRemoteSymbol(spade.query.quickgrail.entities.Graph graph,
					spade.query.quickgrail.entities.Graph.Remote remote){}
			@Override public void deleteRemoteSymbols(spade.query.quickgrail.entities.Graph graph){}
			@Override public void deleteMetadataSymbol(String symbol){}
			@Override public void deletePredicateSymbol(String symbol){}
		};
	}
}
