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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import spade.core.AbstractEdge;
import spade.core.AbstractTransformer;
import spade.core.AbstractVertex;
import spade.core.Edge;
import spade.core.Graph;
import spade.core.Vertex;
import spade.reporter.audit.OPMConstants;
import spade.utility.HelperFunctions;

/**
 * Labels the processes of each container, and the network sockets and System V
 * IPC objects that only they used, with a `container_id` annotation.
 *
 * A container at runtime is the set of processes in one PID namespace (CLARION,
 * USENIX Security 2021, §4.2). The Audit reporter, with namespaces=true, labels
 * process vertices with their `pid namespace` and `children pid namespace`, and
 * links processes with WasTriggeredBy edges. A container's start is the recorded
 * creation of its first process (its init) in a new PID namespace (§4.2.2). The
 * kernel reuses a namespace ID once the namespace is gone, so a container is a
 * namespace ID from one recorded start to the next start of that ID.
 *
 * A process stays in the PID namespace it was created in. So the transformer first
 * groups the process versions into processes, by the version edges (execve, unshare,
 * setns, setuid and the like). It then follows each process through its recorded
 * events, in order, to find where its children went: into its own namespace, into
 * one it created, whose init the first child is, or into one it joined.
 *
 * A process is labeled only when it is positively identified: it is a container's
 * init, or was created into the container by a process of it, by the process that
 * started it, or by one that had joined its namespace (e.g. by docker exec).
 * Everything else is left as it is: processes of containers whose start is not in
 * the input graph, processes first seen without their creation (`seen time`),
 * children whose creator's unshare or setns is unclear, host processes, and what
 * enters a namespace ID from outside after the exit of its container's init, which
 * ends the namespace.
 *
 * A `network socket` artifact with a `net namespace`, or a `system v message
 * queue` or `system v shared memory` artifact with an `ipc namespace`, gets its
 * processes' label when every process connected to it is labeled with that one
 * container and has the artifact's namespace. A matching namespace alone is not
 * enough, and a shared or ambiguous artifact is left as it is.
 *
 * The result is a copy of the whole input graph: the same vertices and edges,
 * with `container_id` added to those identified. Vertices that already have a
 * `container_id` are copied as they are and not used to identify containers:
 * QuickGrail's transform stores its result, so a later $base holds labeled
 * copies next to the originals, and transforming it again adds nothing.
 * CONTAINER_LABELS_BUGS.md, beside this file, lists the bugs elsewhere in SPADE
 * that change the output, with their fixes.
 *
 * Limits. Events are ordered by their `time` as a string in the reporter's format
 * ("seconds.milliseconds") and then by `event id`, so a filter that rewrites `time`
 * breaks the result. Containers in the host's PID namespace (docker run --pid=host)
 * are not found, and containers that share a PID namespace, such as those of a pod
 * with a shared process namespace, get one label. A process gets only its innermost
 * container's label; the start of a nested container is an edge from a process of
 * the outer one. Audit records name the process, not the thread. So two threads
 * whose children go to different PID namespaces can be mixed up, and the exit of a
 * thread can be taken for its process's if the thread's creation is missing, as it
 * is without the fix F9 for every thread made with clone3.
 *
 * Events missing from the input leave processes unlabeled. They can also give a
 * wrong label, mainly in these cases:
 *   - If a container's start is missing, a process that enters it through setns gets
 *     the label of the container that had the ID before, unless that one's init is
 *     known to have exited.
 *   - If the creation of a container's first process is missing, the next process
 *     its creator made there counts as the start.
 *   - If a setns into a running container is missing, the process's next child can
 *     count as a new start, which then seems to end the running container.
 *   - If a process's end and the creation of the next process with its host pid are
 *     missing, the reporter takes the two for one, and so can this transformer.
 *
 * Usage:
 *   $labeled = $base.transform(ContainerLabels, '')
 *   $c = $labeled.getVertex(container_id = '4026532270:1700000000.123:7012')
 *
 * Optional argument: hostPidNamespace=&lt;id&gt; gives the host's PID namespace ID;
 * by default it is the kernel's PROC_PID_INIT_INO, 4026531836.
 */
public class ContainerLabels extends AbstractTransformer{

	private static final Logger logger = Logger.getLogger(ContainerLabels.class.getName());

	/** The annotation this transformer adds. */
	public static final String CONTAINER_ID = "container_id";

	/** Initialization argument: the host's PID namespace ID. */
	public static final String ARGUMENT_HOST_PID_NAMESPACE = "hostPidNamespace";

	/**
	 * The host's PID namespace ID by default: the kernel's PROC_PID_INIT_INO
	 * (0xEFFFFFFC, include/linux/proc_ns.h), the fixed ID of the initial PID namespace.
	 */
	static final String PROC_PID_INIT_INO = "4026531836";

	/** `pid namespace` value of processes whose namespaces the reporter never observed. */
	static final String UNOBSERVED_NAMESPACE = "-1";

	/**
	 * The kernel module's "could not read" printed unsigned, as modules without the
	 * fix F7 (CONTAINER_LABELS_BUGS.md) write it. Not a namespace ID. Such a module
	 * labels every unshare(CLONE_NEWPID) version's `children pid namespace` with it,
	 * because it cannot read a namespace that has no process yet.
	 */
	static final String UNREADABLE_NAMESPACE = "4294967295";

	private static final String NEW_PID_NAMESPACE_FLAG = "CLONE_NEWPID";
	private static final String CHILD_SIGNAL_FLAG = "SIGCHLD";
	private static final String THREAD_FLAG = "CLONE_THREAD";

	/** WasTriggeredBy operations that create a process (raw syscall names too, for simplify=false). */
	private static final Set<String> CREATION_OPERATIONS = Collections.unmodifiableSet(new HashSet<String>(
			Arrays.asList(OPMConstants.OPERATION_CLONE, OPMConstants.OPERATION_FORK, "vfork")));

	/**
	 * WasTriggeredBy operations from a new version of a process to the version
	 * before it: execve, unshare and setns; setuid and setgid (their variants by
	 * name with simplify=false), drawn with the default agents=false, as a self-loop
	 * when the IDs do not change; update, when the reporter notices that a process's
	 * user or group changed; and unit, with units=true.
	 */
	private static final Set<String> VERSION_OPERATIONS = Collections.unmodifiableSet(new HashSet<String>(
			Arrays.asList(OPMConstants.OPERATION_EXECVE,
					OPMConstants.OPERATION_UNSHARE, OPMConstants.OPERATION_SETNS,
					OPMConstants.OPERATION_SETUID, "setreuid", "setresuid", "setfsuid",
					OPMConstants.OPERATION_SETGID, "setregid", "setresgid", "setfsgid",
					OPMConstants.OPERATION_UPDATE, OPMConstants.OPERATION_UNIT)));

	/**
	 * WasTriggeredBy operations from a process to itself when it, or one of its threads,
	 * exits (the raw syscall name too, for simplify=false).
	 */
	private static final Set<String> EXIT_OPERATIONS = Collections.unmodifiableSet(new HashSet<String>(
			Arrays.asList(OPMConstants.OPERATION_EXIT, "exit_group")));

	/** Artifact subtypes that may be labeled, with the namespace annotation that ties them to processes. */
	private static final Map<String, String> NAMESPACED_ARTIFACTS;
	static{
		final Map<String, String> map = new HashMap<String, String>();
		map.put(OPMConstants.SUBTYPE_NETWORK_SOCKET, OPMConstants.PROCESS_NET_NAMESPACE);
		map.put(OPMConstants.SUBTYPE_SYSV_MSG_Q, OPMConstants.PROCESS_IPC_NAMESPACE);
		map.put(OPMConstants.SUBTYPE_SYSV_SHARED_MEMORY, OPMConstants.PROCESS_IPC_NAMESPACE);
		NAMESPACED_ARTIFACTS = Collections.unmodifiableMap(map);
	}

	private String hostPidNamespace;

	public ContainerLabels(){
		setParametersInContext();
	}

	@Override
	public boolean initialize(final String arguments){
		super.initialize(arguments);
		final String given = HelperFunctions.parseKeyValPairs(arguments).get(ARGUMENT_HOST_PID_NAMESPACE);
		hostPidNamespace = HelperFunctions.isNullOrEmpty(given) ? PROC_PID_INIT_INO : given;
		return true;
	}

	@Override
	public Graph transform(final Graph graph){
		if(hostPidNamespace == null){
			throw new IllegalStateException("ContainerLabels used before initialize()");
		}
		final Labeling labeling = new Labeling(graph, hostPidNamespace);
		labeling.run();
		logger.log(Level.INFO, labeling.summary());
		return labeling.copyWithLabels();
	}

	////////////////////////////////////////////////////////////////////////////

	/** The order of events, then of the edges' hashes, so that it never depends on the input's order. */
	private static final Comparator<AbstractEdge> EVENT_ORDER = new Comparator<AbstractEdge>(){
		@Override
		public int compare(final AbstractEdge a, final AbstractEdge b){
			final int byEvent = compareEvents(a, b);
			return byEvent != 0 ? byEvent : a.bigHashCode().compareTo(b.bigHashCode());
		}
	};

	/** Orders the events the edges were drawn for: 0 for edges of one event. */
	private static int compareEvents(final AbstractEdge a, final AbstractEdge b){
		final int byTime = timeOf(a).compareTo(timeOf(b));
		return byTime != 0 ? byTime : Long.compare(eventNumberOf(a), eventNumberOf(b));
	}

	private static boolean isBefore(final AbstractEdge a, final AbstractEdge b){
		return compareEvents(a, b) < 0;
	}

	/** Where a process's next child goes. */
	private enum Goes{
		/** Into the process's own PID namespace. */
		OWN,
		/** Into a namespace the process created: the first child there is its init. */
		CREATED,
		/** Into a namespace that existed, which the process joined with setns. */
		JOINED,
		/** After an unshare whose effect was not recorded: into its own, or one it created. */
		OWN_OR_CREATED,
		/** After a setns whose effect was not recorded: into its own, or one that has an init. */
		OWN_OR_JOINED,
		UNKNOWN
	}

	/**
	 * Where a process's next child goes, as its recorded events tell it.
	 *
	 * Kernel rules: a new process's children go into its own PID namespace. Only
	 * unshare(CLONE_NEWPID) and setns into a PID namespace change that. The first
	 * process created after unshare(CLONE_NEWPID) is the new namespace's init, and
	 * until then the namespace has no process. While a process's children go to
	 * another namespace, the kernel refuses it unshare(CLONE_NEWPID) and
	 * clone(CLONE_NEWPID), so an unshare then was for another type.
	 *
	 * These rules hold for each thread, but audit records name only the process. So
	 * what contradicts them may come from another thread, or from a step that is
	 * missing from the input, and is not taken for a container's start. Only a
	 * clone(CLONE_NEWPID) still is, since its flags say that it made the namespace.
	 */
	private static final class NextChild{
		/** The process's own PID namespace, which never changes; null if not known. */
		private final String own;
		private Goes goes;
		/** The other namespace its children go to; null if not known. */
		private String namespace;
		/** The container started in the created namespace, once its init was seen. */
		private Container started;

		private NextChild(final String own, final boolean creationRecorded){
			this.own = own;
			this.goes = creationRecorded ? Goes.OWN : Goes.UNKNOWN;
		}

		private void set(final Goes goes, final String namespace){
			this.goes = goes;
			this.namespace = namespace;
			this.started = null;
		}

		/**
		 * An unshare or setns. `reported` is the `children pid namespace` of the version
		 * it made, which the kernel module read right after the call.
		 *
		 * @return whether it is an unshare that may have created the namespace it
		 *         reports, but may also have been for another namespace type
		 */
		boolean afterStep(final boolean unshare, final String reported){
			if(UNREADABLE_NAMESPACE.equals(reported)){
				// A namespace without a process, so one that this process created, if not by this call. If
				// its children went to another one until now, what it has is not clear
				set(goes == Goes.JOINED || started != null ? Goes.UNKNOWN : Goes.CREATED, null);
			}else if(!isObserved(reported)){
				afterUnrecordedStep(unshare);
			}else if(reported.equals(own)){
				set(Goes.OWN, null);
			}else if(reported.equals(namespace)){
				return false; // for another namespace type, or into the same namespace again
			}else if(!unshare){
				set(Goes.JOINED, reported);
			}else if(goes == Goes.OWN){
				set(Goes.CREATED, reported);
			}else{
				// Either this call created the namespace, or it was for another type and something before it
				// is missing from the input
				set(Goes.UNKNOWN, reported);
				return true;
			}
			return false;
		}

		/**
		 * A kernel module without the fix F2 writes no namespaces for a call made in a
		 * container. If the process's own namespace is known, where its next child lands
		 * tells what the call did.
		 */
		private void afterUnrecordedStep(final boolean unshare){
			if(unshare){
				if(goes == Goes.OWN || goes == Goes.OWN_OR_JOINED){
					set(goes == Goes.OWN && own != null ? Goes.OWN_OR_CREATED : Goes.UNKNOWN, null);
				}
			}else{
				final boolean noneEmpty = goes == Goes.OWN || goes == Goes.JOINED || goes == Goes.OWN_OR_JOINED
						|| started != null; // so a child elsewhere cannot be an init
				set(noneEmpty && own != null ? Goes.OWN_OR_JOINED : Goes.UNKNOWN, null);
			}
		}

		/** After a child that landed in the process's own namespace. */
		void afterChildInOwn(){
			if(goes != Goes.CREATED && goes != Goes.JOINED){
				set(Goes.OWN, null);
			} // else of another thread, whose children go there
		}

		/**
		 * Whether a child that landed in another namespace, `landed`, is its init: the
		 * first in the namespace the process created, or made by a clone(CLONE_NEWPID).
		 */
		boolean startsContainer(final String landed, final boolean cloneNewPid){
			return isFirstInCreated(landed) || (cloneNewPid && !landed.equals(namespace));
		}

		private boolean isFirstInCreated(final String landed){
			return goes == Goes.OWN_OR_CREATED
					|| (goes == Goes.CREATED && started == null && (namespace == null || namespace.equals(landed)));
		}

		void afterStart(final Container container, final boolean cloneNewPid){
			if(isFirstInCreated(container.pidNamespace) && !(cloneNewPid && goes == Goes.OWN_OR_CREATED)){
				set(Goes.CREATED, container.pidNamespace);
				started = container;
			}else{
				// The kernel allows clone(CLONE_NEWPID) only to a thread whose children go to its own
				// namespace, and it does not change where they go
				set(Goes.OWN, null);
			}
		}

		/** Whether a child that landed in another namespace, `landed`, entered one that had an init. */
		boolean entersJoined(final String landed){
			return goes == Goes.OWN_OR_JOINED || (goes == Goes.JOINED && landed.equals(namespace));
		}

		/** The container of this process that a later child landed in; null if none. */
		Container startedIn(final String landed){
			return started != null && landed.equals(namespace) ? started : null;
		}
	}

	/**
	 * One process, as far as the input connects it: the versions that version edges
	 * link. A process stays in the PID namespace it was created in, so every version
	 * is in that one, also a version whose labels miss it.
	 */
	private static final class ProcessHistory{
		final List<String> versions = new ArrayList<String>();
		/** Its unshare, setns, execve and exit, and the creations by it. */
		final List<AbstractEdge> events = new ArrayList<AbstractEdge>();
		/** The edge that created it; null if the input does not have it. */
		AbstractEdge creation;
		/** Created by two edges, which no process is: never labeled. */
		boolean contradictory;
		/** Its PID namespace; null if not known. */
		String pidNamespace;
		/** The processes it created into its own PID namespace. */
		final List<ProcessHistory> children = new ArrayList<ProcessHistory>();
		/** Its exit; null if the input does not have it, or if it may be a thread's (see followChildren). */
		AbstractEdge exit;
	}

	/** One container: a PID namespace ID from its recorded start until the next start of that ID. */
	static final class Container{
		final String pidNamespace;
		final String id;
		private final ProcessHistory init;
		/** The next start of the same ID, which ends this container; null if none. */
		private AbstractEdge end;
		/** The processes created into it from outside: its init, later children of its creator, and entries. */
		private final List<ProcessHistory> members = new ArrayList<ProcessHistory>();

		private Container(final String pidNamespace, final AbstractEdge start, final ProcessHistory init){
			this.pidNamespace = pidNamespace;
			this.init = init;
			this.id = pidNamespace + ":" + timeOf(start) + ":" + nonNull(start.getAnnotation(OPMConstants.EDGE_EVENT_ID));
			members.add(init);
		}

		/**
		 * Whether its init is known to have exited before the event. Within one
		 * millisecond that is not known: a creation has the time of the call, but the
		 * event id of its return.
		 */
		private boolean hasExitedBefore(final AbstractEdge event){
			return init.exit != null && timeOf(init.exit).compareTo(timeOf(event)) < 0;
		}

		/** Whether a process version that started at `time`, which has no event id, can be of this container. */
		private boolean lastsUntil(final String time){
			return end == null || time.compareTo(timeOf(end)) <= 0;
		}
	}

	/**
	 * An event that concerns which container has a PID namespace ID:
	 *   - the start of `container`;
	 *   - the creation of `entered`, a later child of the process that started
	 *     `container`, or, if `container` is null, of one that had joined the namespace;
	 *   - if both are null, an unshare that may have created the namespace.
	 */
	private static final class Arrival{
		final AbstractEdge event;
		final String pidNamespace;
		final Container container;
		final ProcessHistory entered;

		private Arrival(final AbstractEdge event, final String pidNamespace, final Container container,
				final ProcessHistory entered){
			this.event = event;
			this.pidNamespace = pidNamespace;
			this.container = container;
			this.entered = entered;
		}
	}

	/** The identification over one input graph. */
	static final class Labeling{
		private final Graph input;
		private final String hostPidNamespace;

		/** Every vertex by hash, including edge endpoints missing from the vertex set. */
		private final Map<String, AbstractVertex> vertices = new LinkedHashMap<String, AbstractVertex>();
		/** Every process version's process. */
		private final Map<String, ProcessHistory> processes = new HashMap<String, ProcessHistory>();
		/** For each host pid, the last event recorded of a process with it. */
		private final Map<String, AbstractEdge> lastActive = new HashMap<String, AbstractEdge>();

		final List<Container> containers = new ArrayList<Container>();
		private final List<Arrival> arrivals = new ArrayList<Arrival>();
		/** Vertex hash to container id. */
		final Map<String, String> labels = new HashMap<String, String>();

		private int unlabeledContainerProcesses, labeledArtifacts;

		Labeling(final Graph input, final String hostPidNamespace){
			this.input = input;
			this.hostPidNamespace = hostPidNamespace;
		}

		void run(){
			collectProcesses();
			for(final ProcessHistory process : distinctProcesses()){
				followChildren(process);
			}
			findLifetimes();
			labelProcesses();
			labelArtifacts();
		}

		////////////////////////////////////////////////////////////////////////
		// Processes

		/** Groups the process versions into processes, and gives each its creation and its events. */
		private void collectProcesses(){
			for(final AbstractVertex vertex : input.vertexSet()){
				vertices.put(vertex.bigHashCode(), vertex);
			}
			final List<AbstractEdge> creations = new ArrayList<AbstractEdge>();
			final List<AbstractEdge> others = new ArrayList<AbstractEdge>(); // unshare, setns, execve and exit
			final Map<String, String> sameProcess = new HashMap<String, String>(); // union-find, by vertex hash
			for(final AbstractEdge edge : input.edgeSet()){
				final AbstractVertex child = vertexOf(edge.getChildVertex());
				final AbstractVertex parent = vertexOf(edge.getParentVertex());
				final String operation = edge.getAnnotation(OPMConstants.EDGE_OPERATION);
				if(child == null || parent == null || isLabeled(child) || isLabeled(parent)){
					continue; // labeled copies from an earlier run are not used to identify containers
				}
				if(isProcess(child) || isProcess(parent)){
					// Between two processes, the parent acted: it created, versioned or killed the child
					final String pid = (isProcess(parent) ? parent : child).getAnnotation(OPMConstants.PROCESS_PID);
					final AbstractEdge earlier = lastActive.get(pid);
					if(earlier == null || isBefore(earlier, edge)){
						lastActive.put(pid, edge);
					}
				}
				if(!OPMConstants.WAS_TRIGGERED_BY.equals(edge.type()) || !isProcess(child) || !isProcess(parent)){
					continue;
				}
				if(CREATION_OPERATIONS.contains(operation)){
					creations.add(edge);
				}else if(VERSION_OPERATIONS.contains(operation)){
					union(sameProcess, child.bigHashCode(), parent.bigHashCode());
				}
				if(OPMConstants.OPERATION_UNSHARE.equals(operation) || OPMConstants.OPERATION_SETNS.equals(operation)
						|| OPMConstants.OPERATION_EXECVE.equals(operation) || EXIT_OPERATIONS.contains(operation)){
					others.add(edge);
				}
			}
			final Map<String, ProcessHistory> processByRoot = new HashMap<String, ProcessHistory>();
			for(final Map.Entry<String, AbstractVertex> entry : vertices.entrySet()){
				if(!isProcess(entry.getValue()) || isLabeled(entry.getValue())){
					continue;
				}
				final String root = find(sameProcess, entry.getKey());
				ProcessHistory process = processByRoot.get(root);
				if(process == null){
					process = new ProcessHistory();
					processByRoot.put(root, process);
				}
				process.versions.add(entry.getKey());
				processes.put(entry.getKey(), process);
			}
			for(final AbstractEdge event : others){
				processOf(event.getParentVertex()).events.add(event);
			}
			Collections.sort(creations, EVENT_ORDER); // so that the order of the input never matters
			for(final AbstractEdge creation : creations){
				processOf(creation.getParentVertex()).events.add(creation);
				final ProcessHistory child = processOf(creation.getChildVertex());
				child.contradictory |= child.creation != null;
				child.creation = creation;
			}
			for(final ProcessHistory process : processByRoot.values()){
				process.pidNamespace = pidNamespaceOf(process);
			}
		}

		/** The vertex with the endpoint's hash, preferring the one in the vertex set. */
		private AbstractVertex vertexOf(final AbstractVertex endpoint){
			if(endpoint == null){
				return null;
			}
			final String hash = endpoint.bigHashCode();
			AbstractVertex vertex = vertices.get(hash);
			if(vertex == null){
				vertex = endpoint;
				vertices.put(hash, vertex);
			}
			return vertex;
		}

		private ProcessHistory processOf(final AbstractVertex version){
			return processes.get(version.bigHashCode());
		}

		private Set<ProcessHistory> distinctProcesses(){
			return new LinkedHashSet<ProcessHistory>(processes.values());
		}

		/** The PID namespace recorded at the process's creation, else the only one its versions name. */
		private String pidNamespaceOf(final ProcessHistory process){
			if(process.creation != null){
				final String atCreation = pidNamespace(process.creation.getChildVertex());
				if(isObserved(atCreation)){
					return atCreation;
				}
			}
			String only = null;
			for(final String version : process.versions){
				final String namespace = vertices.get(version).getAnnotation(OPMConstants.PROCESS_PID_NAMESPACE);
				if(isObserved(namespace)){
					if(only != null && !only.equals(namespace)){
						return null;
					}
					only = namespace;
				}
			}
			return only;
		}

		private String pidNamespace(final AbstractVertex version){
			return vertexOf(version).getAnnotation(OPMConstants.PROCESS_PID_NAMESPACE);
		}

		////////////////////////////////////////////////////////////////////////
		// Where a process's children go

		/**
		 * Follows one process through its events, in order, and finds what each of its
		 * children is: a container's init, a process created into a container, or one in
		 * the process's own PID namespace.
		 *
		 * Only the versions that unshare and setns make are read for where children go.
		 * Reporters without the fix F17 (CONTAINER_LABELS_BUGS.md) give the versions after
		 * them the namespaces the process was created with.
		 */
		private void followChildren(final ProcessHistory process){
			Collections.sort(process.events, EVENT_ORDER);
			final String own = process.pidNamespace;
			final NextChild next = new NextChild(own, process.creation != null);
			boolean threads = false;
			for(final AbstractEdge event : process.events){
				final String operation = event.getAnnotation(OPMConstants.EDGE_OPERATION);
				if(OPMConstants.OPERATION_EXECVE.equals(operation)){
					threads = false; // the kernel ends the other threads
				}else if(EXIT_OPERATIONS.contains(operation)){
					// Maybe of a thread. It is taken for the process's if no thread is recorded since the last
					// execve, and nothing of its host pid after it
					process.exit = threads || isPidActiveAfter(event) ? null : event;
				}else if(CREATION_OPERATIONS.contains(operation)){
					threads |= nonNull(event.getAnnotation(OPMConstants.EDGE_FLAGS)).contains(THREAD_FLAG);
					followChild(process, event, next);
				}else{
					final AbstractVertex version = vertexOf(event.getChildVertex());
					final String in = version.getAnnotation(OPMConstants.PROCESS_PID_NAMESPACE);
					final String reported = version.getAnnotation(OPMConstants.PROCESS_PID_CHILDREN_NAMESPACE);
					if(isObserved(in) && !in.equals(own)){
						next.set(Goes.UNKNOWN, null); // of another process with the same host pid (see labelProcesses)
					}else if(next.afterStep(OPMConstants.OPERATION_UNSHARE.equals(operation), reported)){
						arrivals.add(new Arrival(event, reported, null, null));
					}
				}
			}
		}

		/**
		 * Whether anything is recorded of the exit's host pid after it. Then it was a
		 * thread's exit, or a later process has the host pid.
		 */
		private boolean isPidActiveAfter(final AbstractEdge exit){
			final AbstractEdge last = lastActive.get(vertexOf(exit.getChildVertex()).getAnnotation(OPMConstants.PROCESS_PID));
			return last != null && isBefore(exit, last);
		}

		private void followChild(final ProcessHistory process, final AbstractEdge creation, final NextChild next){
			final ProcessHistory child = processOf(creation.getChildVertex());
			final String landed = pidNamespace(creation.getChildVertex());
			if(child.contradictory || !isObserved(landed)){
				return;
			}
			final boolean cloneNewPid = isCloneIntoNewPidNamespace(creation);
			if(landed.equals(process.pidNamespace)){
				process.children.add(child);
				next.afterChildInOwn();
			}else if(isContainerNamespace(landed) && next.startsContainer(landed, cloneNewPid)){
				final Container container = new Container(landed, creation, child);
				arrivals.add(new Arrival(creation, landed, container, null));
				next.afterStart(container, cloneNewPid);
			}else if(next.startedIn(landed) != null){
				arrivals.add(new Arrival(creation, landed, next.startedIn(landed), child));
			}else if(next.entersJoined(landed)){
				arrivals.add(new Arrival(creation, landed, null, child));
				next.set(Goes.JOINED, landed);
			}else{
				next.set(Goes.UNKNOWN, landed); // not what the recorded steps of one thread tell
			}
		}

		/**
		 * Whether a creation edge has the flags of a clone(CLONE_NEWPID). The reporter
		 * writes a clone with SIGCHLD as fork or vfork. It also writes the first argument
		 * of fork and vfork as flags, though they have none, whatever the caller left in
		 * that register. That is taken for a clone(CLONE_NEWPID) only if it has
		 * CLONE_NEWPID and SIGCHLD but not CLONE_THREAD, which the kernel refuses with
		 * CLONE_NEWPID.
		 */
		private static boolean isCloneIntoNewPidNamespace(final AbstractEdge creation){
			final String flags = nonNull(creation.getAnnotation(OPMConstants.EDGE_FLAGS));
			return flags.contains(NEW_PID_NAMESPACE_FLAG) && !flags.contains(THREAD_FLAG)
					&& (flags.contains(CHILD_SIGNAL_FLAG)
						|| OPMConstants.OPERATION_CLONE.equals(creation.getAnnotation(OPMConstants.EDGE_OPERATION)));
		}

		////////////////////////////////////////////////////////////////////////
		// Containers and their processes

		/**
		 * Goes through what came into each PID namespace ID, in order. The kernel gives an
		 * ID again only after its namespace is gone, so the next start of the ID ends a
		 * container. The exit of its init ends the namespace too, moments after its record.
		 * So what enters the ID from outside later is left: as a rule, the start of the
		 * container that it entered is missing.
		 */
		private void findLifetimes(){
			Collections.sort(arrivals, new Comparator<Arrival>(){
				@Override
				public int compare(final Arrival a, final Arrival b){
					return EVENT_ORDER.compare(a.event, b.event);
				}
			});
			final Map<String, Container> latest = new HashMap<String, Container>();
			final Set<String> unclear = new HashSet<String>(); // IDs that may have a newer container than the latest
			for(final Arrival arrival : arrivals){
				final String id = arrival.pidNamespace;
				final Container container = latest.get(id);
				if(arrival.entered != null){
					// A container's creator holds its namespace, so nobody else can have made another with the ID
					final boolean certain = arrival.container != null ? arrival.container == container
							: container != null && !unclear.contains(id);
					if(certain && !container.hasExitedBefore(arrival.event)){
						container.members.add(arrival.entered);
					}
				}else if(arrival.container != null){
					if(container != null){
						container.end = arrival.event;
					}
					containers.add(arrival.container);
					latest.put(id, arrival.container);
					unclear.remove(id);
				}else{
					unclear.add(id);
				}
			}
		}

		/**
		 * A container's processes: its init, the processes created into its namespace from
		 * outside, and all that these create into it. Each process has one creation, so it
		 * comes up once, for one container.
		 */
		private void labelProcesses(){
			for(final Container container : containers){
				final Deque<ProcessHistory> frontier = new ArrayDeque<ProcessHistory>(container.members);
				while(!frontier.isEmpty()){
					final ProcessHistory process = frontier.poll();
					frontier.addAll(process.children);
					// If a process's end and the next creation with its host pid are missing, the reporter
					// takes the next process for a new version of this one. Versions that show it, by
					// another namespace or a start after the container's end, are left
					for(final String version : process.versions){
						final AbstractVertex vertex = vertices.get(version);
						final String namespace = vertex.getAnnotation(OPMConstants.PROCESS_PID_NAMESPACE);
						final String startTime = vertex.getAnnotation(OPMConstants.PROCESS_START_TIME);
						if((!isObserved(namespace) || container.pidNamespace.equals(namespace))
								&& startTime != null && container.lastsUntil(startTime)){
							labels.put(version, container.id);
						}
					}
				}
			}
			for(final String version : processes.keySet()){
				if(!labels.containsKey(version) && isContainerNamespace(
						vertices.get(version).getAnnotation(OPMConstants.PROCESS_PID_NAMESPACE))){
					unlabeledContainerProcesses++;
				}
			}
		}

		////////////////////////////////////////////////////////////////////////
		// Artifacts

		/**
		 * A network socket with a `net namespace`, or a System V message queue or shared
		 * memory with an `ipc namespace`, gets the label of the processes connected to it
		 * when they are all labeled with the same container and all have the artifact's
		 * namespace. An artifact also connected to a vertex of unknown kind is left, since
		 * that vertex may be another process: QuickGrail exports an edge endpoint missing
		 * from a graph's vertex set as a spade.core.Vertex with only its hash, whose type
		 * is the generic `Vertex`.
		 */
		private void labelArtifacts(){
			final Map<String, Set<String>> processesByArtifact = new HashMap<String, Set<String>>();
			final Set<String> nextToAnUnknownVertex = new HashSet<String>();
			for(final AbstractEdge edge : input.edgeSet()){
				final AbstractVertex child = vertexOf(edge.getChildVertex());
				final AbstractVertex parent = vertexOf(edge.getParentVertex());
				if(child == null || parent == null){
					continue;
				}
				if(namespaceKey(child) != null){
					connect(child, parent, processesByArtifact, nextToAnUnknownVertex);
				}else if(namespaceKey(parent) != null){
					connect(parent, child, processesByArtifact, nextToAnUnknownVertex);
				}
			}
			for(final Map.Entry<String, Set<String>> entry : processesByArtifact.entrySet()){
				final AbstractVertex artifact = vertices.get(entry.getKey());
				final String key = namespaceKey(artifact);
				final String namespace = artifact.getAnnotation(key);
				String containerId = null;
				boolean unambiguous = !nextToAnUnknownVertex.contains(entry.getKey());
				for(final String processHash : entry.getValue()){
					final String label = labelOf(processHash);
					if(!unambiguous || label == null || (containerId != null && !containerId.equals(label))
							|| !namespace.equals(vertices.get(processHash).getAnnotation(key))){
						unambiguous = false;
						break;
					}
					containerId = label;
				}
				if(unambiguous){
					labels.put(entry.getKey(), containerId);
					labeledArtifacts++;
				}
			}
		}

		/** Records what a qualifying artifact is connected to: a process, or a vertex of unknown kind. */
		private static void connect(final AbstractVertex artifact, final AbstractVertex other,
				final Map<String, Set<String>> processesByArtifact, final Set<String> nextToAnUnknownVertex){
			if(isProcess(other)){
				addToSet(processesByArtifact, artifact.bigHashCode(), other.bigHashCode());
			}else if(HelperFunctions.isNullOrEmpty(other.type()) || Vertex.typeValue.equals(other.type())){
				nextToAnUnknownVertex.add(artifact.bigHashCode());
			}
		}

		/** This run's label of the vertex, or the one it already had. */
		private String labelOf(final String hash){
			final String label = labels.get(hash);
			return label != null ? label : vertices.get(hash).getAnnotation(CONTAINER_ID);
		}

		/** The namespace annotation that may tie this unlabeled artifact to processes, or null. */
		private static String namespaceKey(final AbstractVertex vertex){
			if(!OPMConstants.ARTIFACT.equals(vertex.type()) || isLabeled(vertex)){
				return null;
			}
			final String key = NAMESPACED_ARTIFACTS.get(vertex.getAnnotation(OPMConstants.ARTIFACT_SUBTYPE));
			return key == null || HelperFunctions.isNullOrEmpty(vertex.getAnnotation(key)) ? null : key;
		}

		////////////////////////////////////////////////////////////////////////
		// Output

		/**
		 * A copy of the input graph with `container_id` added. Vertices and edges that
		 * do not change keep their hashes; an edge to a labeled vertex is a new edge
		 * with the same annotations.
		 */
		Graph copyWithLabels(){
			final Map<String, AbstractVertex> copies = new HashMap<String, AbstractVertex>();
			final Graph output = new Graph();
			for(final AbstractVertex vertex : input.vertexSet()){
				output.putVertex(copyOf(vertex, copies));
			}
			for(final AbstractEdge edge : input.edgeSet()){
				final AbstractVertex child = copyOf(edge.getChildVertex(), copies);
				final AbstractVertex parent = copyOf(edge.getParentVertex(), copies);
				final boolean endpointsKept = !labeledHere(edge.getChildVertex()) && !labeledHere(edge.getParentVertex());
				final AbstractEdge copy = endpointsKept && edge.isReferenceEdge()
						? new Edge(edge.bigHashCode(), child, parent) : new Edge(child, parent);
				copy.addAnnotations(edge.getCopyOfAnnotations());
				output.putEdge(copy);
			}
			return output;
		}

		private boolean labeledHere(final AbstractVertex vertex){
			return vertex != null && labels.containsKey(vertex.bigHashCode());
		}

		/** The copy of the vertex, the same object for every edge; null for a missing endpoint. */
		private AbstractVertex copyOf(final AbstractVertex vertex, final Map<String, AbstractVertex> copies){
			if(vertex == null){
				return null;
			}
			final String hash = vertex.bigHashCode();
			AbstractVertex copy = copies.get(hash);
			if(copy == null){
				final String label = labels.get(hash);
				if(label == null){
					copy = vertex.copyAsVertex();
				}else{
					copy = new Vertex();
					copy.addAnnotations(vertex.getCopyOfAnnotations());
					copy.addAnnotation(CONTAINER_ID, label);
				}
				copies.put(hash, copy);
			}
			return copy;
		}

		String summary(){
			return "ContainerLabels: " + containers.size() + " container(s) started in the graph; "
					+ (labels.size() - labeledArtifacts) + " process vertices and " + labeledArtifacts
					+ " artifacts labeled; " + unlabeledContainerProcesses
					+ " process vertices in a container's PID namespace left (no recorded start, or not linked to one)";
		}

		////////////////////////////////////////////////////////////////////////
		// Helpers

		private boolean isContainerNamespace(final String pidNamespace){
			return isObserved(pidNamespace) && !hostPidNamespace.equals(pidNamespace);
		}
	}

	private static boolean isProcess(final AbstractVertex vertex){
		return OPMConstants.PROCESS.equals(vertex.type());
	}

	/** Labeled by an earlier run: QuickGrail's transform stores its result, so $base holds such copies. */
	private static boolean isLabeled(final AbstractVertex vertex){
		return vertex.getAnnotation(CONTAINER_ID) != null;
	}

	private static boolean isObserved(final String pidNamespace){
		return !HelperFunctions.isNullOrEmpty(pidNamespace) && !UNOBSERVED_NAMESPACE.equals(pidNamespace)
				&& !UNREADABLE_NAMESPACE.equals(pidNamespace);
	}

	private static String timeOf(final AbstractEdge edge){
		return nonNull(edge.getAnnotation(OPMConstants.EDGE_TIME));
	}

	private static long eventNumberOf(final AbstractEdge edge){
		return parseLong(edge.getAnnotation(OPMConstants.EDGE_EVENT_ID));
	}

	/** Union-find: the representative of the hash's group. */
	private static String find(final Map<String, String> parents, final String hash){
		String root = hash;
		for(String next = parents.get(root); next != null; next = parents.get(root)){
			root = next;
		}
		for(String at = hash; !at.equals(root);){
			at = parents.put(at, root);
		}
		return root;
	}

	private static void union(final Map<String, String> parents, final String a, final String b){
		final String rootA = find(parents, a), rootB = find(parents, b);
		if(!rootA.equals(rootB)){
			parents.put(rootA, rootB);
		}
	}

	private static <K, V> void addToSet(final Map<K, Set<V>> map, final K key, final V value){
		Set<V> set = map.get(key);
		if(set == null){
			set = new HashSet<V>();
			map.put(key, set);
		}
		set.add(value);
	}

	private static String nonNull(final String value){
		return value == null ? "" : value;
	}

	private static long parseLong(final String value){
		try{
			return value == null ? 0L : Long.parseLong(value);
		}catch(NumberFormatException e){
			return 0L;
		}
	}
}
