# Bugs That Affect ContainerLabels

`ContainerLabels` labels what the Audit reporter recorded and what QuickGrail
exports from a storage. Bugs in the kernel module, the audit bridge, the Audit
reporter, QuickGrail and the storages change that input, and so the labels, or
keep `transform` from finishing. This file says what each of them does to the
transformer. Pull requests #186 to #200 fix them; the numbers F1 to F38 are those
of the `BUG_FIXES.md` they add.

The transformer needs a trace recorded with `namespaces=true`, which needs SPADE's
kernel module; without namespace labels it labels nothing.
`cfg/spade.reporter.Audit-with-namespace-awareness.config` sets it, but also sets
`networkAddressTranslation=true`, which can freeze the system without F3. Set that
to `false` until #188 is merged.

## Summary

With the fixes, the transformer labeled every container of four real traces, and
every process recorded in them, and nothing wrongly: three of the traces on
PostgreSQL, Neo4j and Quickstep, and the largest on PostgreSQL, the only storage
tried (see "With the fixes").

On `clarion-transformer-dev` alone, with no audit event lost, the transformer
labeled all 24 containers on Quickstep but only 4 on PostgreSQL, and `transform`
failed on Neo4j (see "Without the fixes"). These fixes matter most there:

| To | Merge |
|---|---|
| use the transformer on PostgreSQL | F5 (#196), or F4 or F25 (#190) |
| use it on Neo4j | F6 (#197), and F30 (#199) |
| use it on Quickstep | F30 and F23 (#199) |
| label all of a multi-threaded process | F11 (#192) |
| lose no events while recording | F8 (#191), and the settings under "Not fixed" |
| label processes created with clone3 or run by a vfork child | F9 (#187), F28 (#192) |
| record with `networkAddressTranslation=true` | F3 (#188) |
| transform graphs the size of a microservice benchmark | F31 to F34 (#199) |

## Wrong or missing labels

A container's start can be missing from the graph, or not be recognized. The
container is then not labeled. A process that enters it through setns, as
`docker exec` does, gets the label of the container that had its namespace ID
before, if there was one whose first process is not known to have exited. Below,
"loses a start" means both effects. The class comment of `ContainerLabels` lists the
other ways in which missing events can give a wrong label.

| Fix | Bug | Effect without the fix |
|---|---|---|
| F11 (#192) | A thread's exit ends its whole process's state. | The process is seen again as a new one with `-1` labels, apart from its creation. Those versions (9,564 of container processes in one trace), everything the process creates from then on, and the sockets they use are not labeled. |
| F8 (#191) | auditd's af_unix plugin drops events, unnoticed, whenever SPADE falls behind: 39% of the events of one trace. | A lost creation leaves the process and everything after it unlabeled. A lost unshare, or the lost creation of a container's first process, loses a start. |
| F9 (#187) | Processes and threads created with clone3 have no creation record. glibc's `posix_spawn` and, since glibc 2.34, `pthread_create` use clone3. | Such a process, and everything it creates, is not labeled; if it is a container's first process, its start is lost. In a container with Docker's default seccomp profile, which refuses clone3, glibc uses clone instead, so this concerns only runc's own threads, which end when runc runs the container's program. It matters on the host and in containers that allow clone3, such as `--privileged` ones. There, the exit of such a thread can also look like the exit of its process. If that is the container's first process, and nothing is recorded of it afterwards, what `docker exec` starts in the container from then on is not labeled. |
| F28 (#192) | A vfork child's own events can reach the reporter before the vfork that created it. | The process as created is labeled, but the program it runs appears apart from it, first seen with `-1` labels, and is not labeled: 231 processes in one trace, host processes included. |
| F4, F25 (#190); F5 (#196) | Process names from the kernel module's network records end in NULs, and one NUL makes PostgreSQL's COPY drop the whole batch of vertices. | On PostgreSQL, whole batches of vertices are missing (13,211 of the 31,429 vertices that edges point to, in one trace), and most starts with them. Any one of the three keeps the NULs out. F5 also escapes double quotes, which can break a batch too. |
| F18 (#189) | A process that sudo starts for SPADE's own user is not recorded as created. | It is first seen in its own later syscalls, with `-1` labels. With a kernel module that has F7, a container that it starts with unshare(CLONE_NEWPID) is not labeled, since it may have joined the namespace before. Without F7 the container is found (see "Handled by the transformer"). |
| F2 (#186) | The kernel module writes no namespaces for an unshare or setns called inside a container. | The version after the call has no namespaces, so the sockets it uses are not labeled. Containers started inside containers are mostly found all the same (see "Handled by the transformer"). |
| F17 (#192) | After an unshare or setns, the reporter keeps the namespaces the process was created with. | The sockets of a process that itself changed its network namespace carry the old one. Those it uses before its next execve are not labeled. After that execve, the process's version carries the old one too, so they are labeled, with the old `net namespace`. Process labels do not change (see "Handled by the transformer"). |
| F16 (#195) | Replaying a log without `handleLocalEndpoints` drops the kernel module's network records if the log's first network event is a syscall record, as it usually is. | The replay has none of the module's sockets, so none is labeled: in one trace, the 72,139 sockets next to container processes became none. |
| F23 (#199) | A Quickstep query does not see the batch not yet sent, up to `batchTimeIntervalInSeconds` (180 s) of events. | `transform` on Quickstep misses the last minutes of a trace. |
| F30 (#199) | `transform` on Quickstep or Neo4j misses part of the result it has just stored. | Labeled vertices are in `$base` but not in the result: 16 of 40,056 in one trace on Quickstep. |
| F38 (#198) | Quickstep's export doubles every backslash in a value. | The labels do not change, but the copy of a vertex whose values hold a backslash, such as a command line, differs from the input vertex and is added to `$base` as another one: 12 process vertices in one trace. |

The kernel module's fixes take effect only once the rebuilt module is loaded,
which takes a reboot; F27 (#194) warns when an older build is still loaded.

## `transform` fails, takes too long, or has nothing to label

| Fix | Bug | Effect without the fix |
|---|---|---|
| F6 (#197) | QuickGrail's Cypher uses `exists()`, which Neo4j 5 removed. | `transform` fails on Neo4j, as does every QuickGrail query that builds a graph. |
| F31 (#199) | On Neo4j, every lookup of vertices or edges by hash scans the database. | Time grows with the square of the graph: on a trace of six containers (40,056 vertices, 122,462 edges), 1,132 s on Neo4j, against 33 s with F31 and F32. |
| F32 (#199) | `transform` looks its result up 100 hashes at a time, and on PostgreSQL and Quickstep each lookup scans a whole table. | Time grows with the square of the graph: on DeathStarBench's media microservices (754,107 vertices, 2,105,041 edges), 12,986 s on PostgreSQL, against 457 s with F31 and F32. |
| F33 (#199) | On Neo4j, QuickGrail updates a whole graph in one transaction. | On the media microservices, `transform` on Neo4j runs out of SPADE's 8 GB heap, and later queries are ended by the transaction timeout. |
| F34 (#199) | `transform` holds up to four copies of the graph while putting its result. | On the media microservices, `transform` on Quickstep runs out of SPADE's 8 GB heap. |
| F35 (#200) | A query that ends in an `Error`, such as running out of memory, closes the client's connection without a log line. | A `transform` that runs out of memory ends with `Error: null`, and SPADE's log has nothing about it. |
| F21 (#200) | A failed query leaves its variables bound to graphs it never filled. | After a failed `transform`, `$labeled` names a graph that was never filled. |
| F3 (#188) | The netfilter hook, on with `networkAddressTranslation=true`, can sleep in atomic context. | The system can freeze while recording, so there is no trace to label. |
| F19 (#194) | The reporter starts even if its audit bridge cannot read auditd's socket. | The graph is empty. |

## The boundary, not the labels

F15 (#193): the reporter does not follow descriptors through openat2,
close_range and close-on-exec at execve. A container's start then misses most of
runc's files, and after an execve some operations are drawn to files the process
no longer has open. The labels do not change, but the boundary of a container,
its labeled processes and the artifacts they used, misses those files and gains
wrong edges.

## Handled by the transformer

The transformer follows each process through its recorded events, since a process
never leaves the PID namespace it was created in, and reads where its children go
only from its unshare and setns versions. So these do not change the labels of
processes:

- F7 (#186): after unshare(CLONE_NEWPID), the kernel module gives the new version
  `children pid namespace` 4294967295 instead of the new namespace's ID. On an
  unshare this means that the new namespace has no process yet, so the next process
  created in it is the container's first, even if the creation of the one that
  called unshare was not recorded (F18) or was lost (F8).
- F17 (#192): an execve, setuid or setgid version after an unshare or setns carries
  the namespaces the process was created with. The transformer does not read those.
- F2 (#186), in most cases: where the next child lands tells what the call did. It
  cannot tell if the process was first seen without its creation, so that its own
  namespace is not known, or after a setns followed by an unshare.
- F1 (#186): the module's `ns pid` is the PID in the creator's namespace, not the
  process's own. The transformer does not use it.

What enters a namespace ID after its container's first process has exited is not
labeled. Audit records name the process for the exit of a thread too (see F11), so
the transformer takes an exit for the process's own only if no thread of it is
recorded since its last execve, and nothing that it did afterwards.

`ContainerLabelsTest` runs its scenarios, which are synthetic traces, as recorded
with and without F7 and with and without F17, and has scenarios without F2.

## Not fixed

These are in the `BUG_FIXES.md` of #194.

- auditd and the kernel can drop audit records under load (N10, N14, N17), with
  the effects of F8's lost events. These reduce the losses: booting with `audit=1`,
  a larger backlog limit (`auditctl -b`), a larger `net.core.rmem_default` when
  auditd starts, a larger `net.core.wmem_default` before SPADE starts its Audit
  reporter, a larger `q_depth` in auditd, and auditd's `log_format = RAW` (N15).
  With F13 (#194) the reporter warns when the kernel was not booted with
  `audit=1`, when auditd writes ENRICHED records, and when the bridge counts
  missing events.
- runc creates descriptors with syscalls the audit rules leave out (N21), so the
  files it opens relative to them are missing from the graph. Labels do not
  change.

## Without the fixes

Three workloads were recorded and labeled with `clarion-transformer-dev` and this
transformer alone, so with that branch's kernel module, audit bridge, reporter and
storages: Docker runs and execs, nesting and reused namespace IDs; bubblewrap,
sudo and a program that calls `posix_spawn`; and six containers of DeathStarBench's
media microservices. udev's and PostgreSQL's own activity was left out. Each
workload was recorded twice:

- with larger buffers: an audit backlog limit of 65,536 (262,144 for the media
  microservices) and a `net.core.wmem_default` of 128 MB, and for the media
  microservices also auditd's `log_format = RAW` and a netlink buffer of 512 MB. No
  event was lost.
- with Ubuntu 24.04's defaults. SPADE never received 19% to 30% of the events that
  auditd logged (F8), and auditd itself never received 24 events of the media
  microservices (N14).

All three storages were attached. `networkAddressTranslation` was off (F3), and
Quickstep's `batchTimeIntervalInSeconds` was 30, its minimum, so F23 does not show.
The labels were compared with the kernel's own record of every process and thread it
created (ftrace), which depends on neither SPADE nor auditd. A container is any PID
namespace started during the recording. A process counts as labeled if one of its
versions is, so F28, which costs single versions, does not show.

| Labeled, of those the kernel created | PostgreSQL | Quickstep | Neo4j |
|---|---|---|---|
| Larger buffers: containers | 4 of 24 | 24 of 24 | `transform` fails |
| processes in them | 9 of 54 | 50 of 54 | |
| threads in them | 0 of 193 | 49 of 193 | |
| Ubuntu's defaults: containers | 5 of 24 | 15 of 24 | `transform` fails |
| processes in them | 11 of 54 | 31 of 54 | |
| threads in them | 0 of 187 | 13 of 187 | |

On PostgreSQL, 108 and 88 batches of vertices were rejected, every one for a NUL
(F4, F5, F25), which left 42% and 43% fewer vertices than on Quickstep. On Neo4j,
`transform` fails on every trace (F6).

Quickstep stores every vertex, so it shows what the other bugs cost. Its processes
and threads without a label, each counted under the first of these causes that
applies to it, or else to the process that created it:

| Cause | Larger buffers | Ubuntu's defaults |
|---|---|---|
| Labeled and stored, but missing from `transform`'s result (F30) | 4 | 1 |
| A thread of runc, created with clone3 (F9) | 99 | 98 |
| A record of its creation, or of its container's start, lost between auditd and SPADE (F8) | 0 | 82 |
| Created by a process that the reporter forgot when one of its threads exited (F11) | 45 | 16 |
| Total | 148 of 247 | 197 of 241 |

Apart from runc's own threads, F11 is the largest cause when no event is lost, and
lost events are with Ubuntu's defaults. Each of the nine containers missed there lost
a record of its start (F8). With larger buffers, 58 of the 199 network sockets of
container processes in the result are labeled; the other 141 were used by a process
the reporter forgot or by its children (F11).

Nothing was labeled wrongly, and a container started before the recording stayed
unlabeled. Fifteen more recordings of these workloads with Ubuntu's defaults, made in
the same way, were replayed into Quickstep: SPADE had never received 7% to 25% of
their events, 91 of their 122 containers were labeled, and nothing wrongly.

`transform` took 6 to 57 s on PostgreSQL and 15 to 125 s on Quickstep. With the
fixes, the same workloads take 3 to 11 s and 4 to 13 s.

## With the fixes

Four traces were recorded with fixed kernel modules: Docker runs and execs, nesting
and reused namespace IDs; bubblewrap, sudo and `posix_spawn`; DeathStarBench's media
microservices; and six of its containers. They were replayed into PostgreSQL, Neo4j
and Quickstep with all the fixes, and the labels compared with the fixed module's
record of every process created, in auditd's own log.

With the transformer of #201, on every storage, each of the 70 containers got its own
`container_id`, all 29,966 versions of the processes created in them were labeled with
it and no other process was, a container started before tracing stayed unlabeled, and
all 72,472 sockets next to container processes were labeled. Transforming one trace
again, with the first result in `$base`, gave the same labels and added nothing. On
the media microservices (754,107 vertices), `transform` took 372 s on PostgreSQL,
292 s on Quickstep and 594 s on Neo4j, in SPADE's 8 GB heap. `TRACE_VALIDATION.md` in
#201 has the details.

The transformer here finds containers in another way, which also handles the cases
above that #201's does not. On these traces it gives the same labels as #201's: on
every storage for the three smaller ones, and on PostgreSQL, the only storage tried,
for the media microservices.

The other fixes in #186 to #200 (F10, F12 to F14, F20, F22, F24, F26, F29, F36, F37)
are about recording speed, warnings, safety and other parts of SPADE. They change the
labels only by how far SPADE falls behind, and so how many events F8 loses.
