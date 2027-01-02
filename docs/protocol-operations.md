# CalDAV operation and enforcement index

The [requirements table](requirements.tsv) links the clauses below to positive and negative cases. All listed identifiers have the `CAL-` prefix. The paths refer to classes under `org.busystack.caldav`, except for shared authentication and XML helpers under `org.busystack.dav`.

## DAV request boundary

The DAV security chain admits the configured DAV application credentials or scoped, locally issued bearer grants. Browser proof alone cannot satisfy it. `DavController.request` limits concurrent work before reading a body. `dispatch` parses the external URI and applies request-specific limits, then runs a complete read, including linked resources, under a PostgreSQL repeatable-read snapshot. No member can be read from a newer authorization or content snapshot by a later lookup in that request. The next request checks current access again.

Writes acquire the mutation lock before checking tagged DAV conditions. Resource conditions use public validators under the storage lock. Internal portal revisions do not become HTTP entity tags. Immediately before committing a successful response, including 207, the transaction checks that the account is enabled and the original device or bearer grant and upstream access state still apply. Failure rolls back the mutation. See AUTH-01, IF-01–02, DAV-02–07 and AUTH-R032–052.

| Entry point | Authorization, transaction and failure behavior | Clauses |
|---|---|---|
| DiscoveryController and DavController.options | Canonical public origin, per-target read access and Allow. Advertise sync only for calendars. No scheduling or locking endpoints. | D06–07, D30–32, D48–49, D68, D79, D85, DAV-11–12 |
| get and write | Resolve the authorized resource, check DAV If and HTTP validators. HEAD omits bytes. GET and live properties use the same media type and octet length. | D01–05, D08, D13, D19, D46, DAV-01, DAV-09 |
| propfind and DavProperties.response | Enumerate only permitted descendants. Select names, requested live properties or allprop plus include. Preserve explicit missing and forbidden property statuses. | D09–15, D35–40, D48–53, D58–64, D78, S26–28, XML-02 |
| patch and DavStore.patch | Check write access, protected names and values, with ordered all-or-nothing changes. Preserve dead XML and inherited language. Return failed dependency for siblings. | D16–17, D35–40, D82, INPUT-01, TASK-09 |
| create | Only create a direct child of an existing authorized home or folder. MKCOL has no extended body. MKCALENDAR requires an appropriate set for a nonempty request and prevents nested calendars. | D18, D34, D41–44, D80, DAV-01, INPUT-01 |
| put and CalendarStore | Require an existing writable calendar. Reject unsupported partial requests and validate admission, UID and preconditions before storing bytes and history. | D21, D33, D39, D45–46, R081–082, DAV-03–04 |
| delete | Check calendar membership or owner authority. Preflight recursive binding deletion and stop the transaction on a denied member. | D20, TREE-02, DAV-05 |
| transfer and DavStore | Check both locations and overwrite policy, protect MOVE removal and preserve COPY independence. Validate every affected member and return the failed URL without partial publication. | D22–27, D69, TREE-01–04, DAV-05–06 |
| acl and DavPrivileges | Only an owner can replace editable calendar grants. Restrict principal types, disallow escalation through abstract rights and protect inherited and fixed entries. | D59–72, D77, DAV-13–14 |
| DavPrincipalReports | Principal-match and principal-property-search use visible descendants and groups. ACL principal reporting requires read-acl. Expand-property re-resolves each selected href as the requester. | D73–78, D81, DAV-15 |
| query and CalendarQueryXml | Validate selectors, filter and timezone before scanning even an empty calendar. Use effective instances, bounded matching and the requested projection. | D49–55, R084–094, TIME-01–07 |
| multiget | Validate scope, cardinality and report selection. Resolve distinct hrefs independently, isolate expected missing and denied members and bound total response construction. | D56, DAV-08, INPUT-01 |
| freeBusy and CalendarFreeBusy | Read permitted occupied intervals only. Conceal denied targets, exclude cancelled and transparent data and coalesce periods by busy type. | D47, D57, R030, R091 |
| sync and CalendarStore | Validate shape, level, token and access. Allocate revisions under collection lock. Preserve the delivered cursor, frozen upper revision and retention window. Recheck enabled status and grants on every page. | S01–31, DAV-16–18 |
| DavXml and DavErrors | Bound construction and serialization. Ignore unrecognized command subtrees. Reject extension elements in PCDATA. Preserve complete dead properties. Use per-member or per-property conditions when required. | D28–29, D67, D82–84, XML-01, DAV-10, INPUT-01 |

## Other paths to calendar state

| Entry point | Authorization, transaction and failure behavior | Clauses |
|---|---|---|
| CalendarAdmission and CalendarContent.forStorage | Validate the exact representation on new writes and transfers. Keep a previously accepted object available for GET. Do not execute tasks, contact attachment targets or deliver scheduling messages. | R001–083, R094–102, INPUT-02–11, TASK-01–09 |
| CalendarRecurrence, CalendarDataProjection and TimeRangeMatcher | Preserve authoritative input while projecting individual properties, timezone-adjusted recurrences, nested alarms and exceptions. Fail explicitly at resource limits. | R084–094, TIME-01–07 |
| PortabilityService and ImportStaging | Bind preview and confirmation to the account, security generation, expiry and complete source bytes. Recheck write access at confirmation and the exact admitted resource bytes before commit. Preserve bytes, component identity and timezone context through split and combined exports. Protect temporary downloads and remove abandoned state. | R081–083, PORT-01, DAV-07, AUTH-R086–088 |
| Portal management and group services | Require real recent factors for sensitive operations and current ownership for data changes. A stale review returns 409. Group reconciliation and generation changes commit with grant changes. | D66, D69–72, S10–15, DAV-07, AUTH-R086–088 |
| Shared account and external identity workflows | Local password and passkey login, recovery, subject linking and disablement have distinct proof requirements. External identity is opt-in. Reissued access cannot revive an old credential, browser proof or account-bound continuation. | AUTH-R053–088, DAV-17 |
| Authorization and token endpoints | Validate registered redirects, consent, code and PKCE binding, grant scope, expiry, rotation and revocation. An upstream token cannot authorize a DAV operation. | AUTH-R001–047, AUTH-R075–085, AUTH-R091 |
| Transport, backup and restore | Pin deployed HTTPS origin, isolate credentials and verify supported history. Restore storage and invalidate prior session, credential and synchronization authority in a single database transaction. | D31, D79, S31, AUTH-R089–090, DAV-18, UPGRADE-01 |

The strict profile uses RFC 6578 Depth zero and requires UTC UNTIL where the observance grammar requires it. The two documented compatibility switches affect only those inputs. A repaired calendar object receives its validator on subsequent retrieval. The digest and the UID index cover the authoritative stored representation.
