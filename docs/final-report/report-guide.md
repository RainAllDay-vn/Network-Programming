# Final Report Writing Guide

Instructions for anyone, human or agent, who writes or edits the final report.

## Goal

A final report for IT4062E Network Programming. Apart from the protocol reference in Chapter 4, a
lecturer can read it in about 15 minutes. It
explains what the system does, how it is designed, why it is designed that way, and how well it
works. Chapter 4 is also the complete protocol specification, because the teacher asked for it.

- **Reader:** knows TCP, sockets and threads; has never seen this project or its repository.
- **Length:** at most about 20 numbered pages for all chapters except Chapter 4, which should stay below about 30 pages. A version of 67 pages was rejected as too long.
- **Language:** English, plain and direct.
- **Format:** LaTeX in the HUST / SoICT template (original in `docs/final-report-hust/`), built to
  `reports.pdf`.

## Files

| File | Contents |
|---|---|
| `reports.tex` | Main file; only loads the others |
| `includes/course-info.tex`, `teacher-info.tex`, `document-header.tex` | Cover details |
| `includes/report-style.tex` | Colours, headings, header and footer, diagram styles |
| `content/Abstract.tex`, `content/Chapter1.tex` to `Chapter9.tex` | The text |
| `content/Chapter4-Requests.tex` | The 38 requests (R1 to R38): schema, events, failures; loaded by Chapter 4 |
| `includes/protocol-style.tex` | Table and numbering commands for Chapter 4 |
| `Refs/references.bib` | References |

Build from `docs/final-report`: `pdflatex reports`, `bibtex reports`, then `pdflatex reports` twice.

Details that are not known yet are marked with `\tofill{...}` and print in red. Fill them in with
information from the team; do not guess.

## Level of detail

| Write about | Leave out |
|---|---|
| What a component is responsible for | Class, method, package and module names |
| Protocol concepts: frame layout, message kinds, states, main flows | Full payload tables for every command |
| Names of protocol commands, where they help | Every error code and its trigger |
| Limits that shape the design (32 KiB chunk, 1 MiB frame) | Every timeout, buffer size and constant |
| What is stored and how it is kept consistent | File names, CSV columns, directory layout |
| What was tested and the result | Test file names, shell commands, launch flags |
| Design reasons and trade-offs | Source paths, line numbers, commit history |

**Chapter 4 is the exception.** The teacher requires every protocol message and every scenario,
including failures, to be listed with its schema, none missing. So Chapter 4 does contain all payload
fields, every failure of every request, all error codes and all timeouts. To keep it short, failures
shared by many requests are listed once, and there is one JSON example per group of requests. Class names,
source paths and line numbers stay out there too. If a command, event, field, error code or error
message changes in the program, change Chapter 4 as well.

Test for each sentence: *would it still make sense to someone who will never open the repository?*
If not, rewrite or delete it.

Protocol command names such as `FILE_UPLOAD_INIT` are allowed. They are part of the protocol
design, which the course asks for explicitly, not part of the source code.

## Structure

Abstract with keywords, then one chapter each:

1. **Introduction**: problem, objectives, scope, without section headings
2. **Requirements**: users and roles, the 18 course requirements and how each is met
3. **System design**: architecture choice, server structure, concurrency, storage
4. **Protocol design**: frames, message schemas, connection states, main flows with their failures,
   then the reference: all 38 requests, file data, all 21 events, all 34 error codes, faults and
   abnormal situations. This is the most important chapter; the course requirements mark it
   "very important" and the teacher asked for every case.
5. **Key mechanisms**: access control, large files, conflicting operations, notifications, logging
6. **Implementation**: technology and user interface, with screenshots
7. **Testing and results**
8. **Conclusion and future work**: achievements, limitations, future work
9. **Team member contributions**: supplied by the team

## Facts to keep right

Checked against the source code on 2026-12-28. Recheck if the code changes.

- The protocol is version 2. Progress reports 1 to 3 describe version 1 (different envelope, SQLite,
  one lock per group), so do not copy technical details or screenshots from them.
- Four session states: disconnected, connected, negotiated, authenticated. **Registering does not
  log the user in**; a separate login is needed.
- 38 commands. 21 event types, of which 20 are stored for replay; the transfer-failure event is not.
- Each group has exactly one admin. The admin must transfer the role before leaving.
- Members can browse, search, download, create folders and upload new files. Rename, move, copy,
  delete and overwrite are admin only.
- Locks are per path and never wait: a conflicting operation fails at once. A download holds a
  shared lock for its whole duration; an upload takes an exclusive lock only when it is committed.
- Downloads can resume. Uploads cannot.
- One upload or one download at a time per connection.
- 34 error codes: 32 appear in responses, 2 only in the transfer-failure event.
- Known faults: a reply above 1 MiB, or a file name the server's system does not allow, closes the
  connection without an error reply.
- Default upload limit is 100 MiB, configurable.
- Data is stored in CSV files plus ordinary files on disk, not in a database.
- Passwords are stored as salted SHA-256. Traffic is **not** encrypted. State both as limitations.
- Client and server each have a terminal interface and a Swing graphical interface.

## Honesty rules

- Report only test results that were actually obtained, and say what was not tested.
- Do not claim a grade or write "30/30". List requirements and how they are met.
- Do not invent performance figures, user studies or a division of work among members.
- Name limitations plainly. A report without limitations is not credible.

## Style

- Lead each section with its main point. One idea per paragraph.
- Prefer a figure or table when comparing things or showing a sequence; do not repeat it in prose.
- Every figure and table has a caption and is mentioned in the text.
- No marketing words ("robust", "powerful", "seamless", "cutting-edge").
- Introduce each term once and keep using the same one: *group*, *admin*, *member*, *chunk*, *event*.

## Checklist before submitting

- [ ] No class names, file paths, line numbers or shell commands in the text
- [ ] All 18 requirements appear in the requirements table
- [ ] Builds without errors or undefined references; every page checked visually
- [ ] Screenshots come from the current version and show no personal paths or addresses
- [ ] Names, course code, class, instructor and date on the cover are correct
- [ ] No `\tofill` left: nothing prints in red except the cover title
