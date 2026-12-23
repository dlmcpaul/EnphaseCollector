/*global switchToTab */

// The Migration tab: InfluxDB 1.8 to 2.x.  Server text only ever goes into textContent.
const setupMigration = (() => {
    "use strict";

    const FAST = 2000;
    const SLOW = 30000;
    const AFTER_FAILURE = 5000;
    const STALLED_SECONDS = 60;
    const ACTIVE = new Set(["CHECKING", "RUNNING", "VERIFYING"]);
    // Why something is not copied, in plain words.  A reason not listed here is shown as the server gives it.
    const NOT_COPIED = {
        "has tags": "this application did not write it: it has tags, extra labels this application never adds",
        "has fields other than a float named value": "this application did not write it: its data is not a single decimal number",
        "name contains control characters": "this application did not write it: the name holds characters it never uses",
        "name cannot be written in line protocol": "its name cannot be written to InfluxDB",
        "no readable data in retention policy autogen": "it is listed, but no readable data was found",
        "retention policy other than autogen": "a separate retention policy, which this application does not write to"
    };
    const METRIC_STATES = {
        WAITING: ["fa-clock has-text-grey", "waiting"],
        COPYING: ["fa-sync has-text-info", "copying"],
        VERIFIED: ["fa-check has-text-success", "verified"],
        FAILED: ["fa-times has-text-danger", "failed"]
    };
    const READINESS = {
        READY: ["is-success is-light", "fa-check-circle", "You can go back to InfluxDB 1.8 now"],
        CHECKING: ["", "fa-hourglass-half", "Checking whether you can go back to InfluxDB 1.8"],
        NOT_READY: ["is-warning is-light", "fa-exclamation-triangle", "Not ready to go back to InfluxDB 1.8"],
        UNKNOWN: ["", "fa-question-circle", "Cannot tell whether you can go back to InfluxDB 1.8"]
    };

    function make(tag, content, className) {
        const created = document.createElement(tag);
        created.textContent = content;
        if (className) {
            created.className = className;
        }
        return created;
    }

    function when(instant) {
        return instant ? new Date(instant).toLocaleString(undefined, {dateStyle: "medium", timeStyle: "short"}) : "unknown";
    }

    function number(value) {
        return Number(value).toLocaleString();
    }

    function duration(seconds) {
        const total = Math.max(0, Math.round(seconds));
        const hours = Math.floor(total / 3600);
        const minutes = Math.floor(total % 3600 / 60);
        const parts = [];
        if (hours > 0) {
            parts.push(hours + " h");
        }
        if (hours > 0 || minutes > 0) {
            parts.push(minutes + " min");
        }
        parts.push(total % 60 + " s");
        return parts.join(" ");
    }

    function readingsMissing(rollback) {
        return Boolean(rollback.from) || /lacks readings|not written|still waiting/i.test(rollback.reason || "");
    }

    function headline(run, check) {
        const repair = run.direction === "REPAIR";
        switch (run.state) {
        case "CHECKING":
            return "checking both servers";
        case "RUNNING":
        case "VERIFYING":
            return repair ? "copying missing readings back" : "copying history to InfluxDB 2.x";
        case "READY":
            return "the check passed, nothing is being copied";
        case "DONE":
            return repair ? "done, missing readings are back on the old server" : "done, your history is on InfluxDB 2.x";
        case "FAILED":
            return check && !check.ok ? "the check found problems, nothing was copied" : "stopped with an error";
        default:
            return "nothing is being copied";
        }
    }

    function barColour(state, stalled) {
        if (state === "FAILED") {
            return "is-danger";
        }
        if (stalled) {
            return "is-warning";
        }
        return state === "DONE" ? "is-success" : "is-primary";
    }

    function metricRow() {
        const row = document.createElement("tr");
        const state = document.createElement("td");
        const symbol = document.createElement("i");
        symbol.setAttribute("aria-hidden", "true");
        state.className = "nowrap-whitespace";
        state.append(symbol, document.createElement("span"));
        const points = make("td", "", "has-text-right");
        points.append(make("span", "", "nowrap-whitespace"), document.createTextNode(" "), make("span", "", "nowrap-whitespace"));
        row.append(document.createElement("td"), state, points);
        return row;
    }

    return function (contextPath) {
        const element = (id) => document.getElementById(id);
        const checkButton = element("mig-check-button");
        const startButton = element("mig-start-button");
        const repairButton = element("mig-repair-button");
        const buttons = [checkButton, startButton, repairButton];

        let timer = null;
        let latest = null;      // the last status, which decides the primary button
        let sent = 0;           // requests are numbered so that a late answer never replaces a newer one
        let applied = 0;
        let posting = false;
        let busy = false;
        let offline = true;
        let fast = false;
        let followUps = 0;      // a few quick polls, as the server checks the rollback state in the background

        // Only writes changes, so that screen readers are not told the same thing again
        function text(id, value) {
            const target = element(id);
            const next = String(value);
            if (target.textContent !== next) {
                target.textContent = next;
            }
        }

        function show(id, visible) {
            element(id).classList.toggle("is-hidden", !visible);
        }

        function fillList(id, values) {
            const target = element(id);
            const same = target.children.length === values.length &&
                values.every((value, index) => target.children[index].textContent === value);
            if (!same) {
                target.replaceChildren(...values.map((value) => make("li", value)));
            }
        }

        // The one action that fits the state, or none
        function primaryButton() {
            const {run, rollback, check} = latest;
            if (rollback.status === "NOT_READY" && readingsMissing(rollback)) {
                return repairButton;
            }
            if (run.state === "FAILED") {
                if (check && !check.ok) {
                    return checkButton;
                }
                return run.direction === "COPY" ? startButton : null;
            }
            if (run.state === "READY") {
                return startButton;
            }
            return run.state === "IDLE" ? checkButton : null;
        }

        function renderButtons() {
            const disabled = offline || posting || busy;
            const primary = disabled || !latest ? null : primaryButton();
            buttons.forEach((button) => {
                button.disabled = disabled;
                button.classList.toggle("is-primary", button === primary);
            });
        }

        function renderReadiness(state) {
            const [colour, icon, title] = READINESS[state];
            const classes = element("mig-rollback").classList;
            ["is-success", "is-warning", "is-light"].forEach((name) => classes.toggle(name, colour.split(" ").includes(name)));
            element("mig-rollback").dataset.status = state;
            element("mig-rollback-icon").className = "fas " + icon;
            text("mig-rollback-title", title);
        }

        function renderRollback(rollback, mirror) {
            renderReadiness(rollback.status);
            text("mig-rollback-reason", rollback.reason || "");
            show("mig-rollback-range", Boolean(rollback.from));
            if (rollback.from) {
                text("mig-rollback-range", "Affected time: from " + when(rollback.from) +
                    (rollback.to ? " to " + when(rollback.to) : " until now"));
            }
            text("mig-rollback-newest", when(rollback.newestReading));
            text("mig-rollback-queue", number(mirror.queuedReadings) +
                (mirror.droppedReadings > 0 ? " (" + number(mirror.droppedReadings) + " not written)" : ""));
            text("mig-rollback-checked", rollback.checkedAt ? when(rollback.checkedAt) : "not yet");
        }

        function renderServers(status) {
            const check = status.check;
            text("mig-source", status.source.host + ":" + status.source.port);
            text("mig-target", status.target.host + ":" + status.target.port + ", organisation " + status.target.org);
            const info = (version, days) => {
                if (!check) {
                    return "Not checked yet";
                }
                let result = "Version " + (version || "unknown");
                if (days !== null) {
                    result += days === 0 ? ", keeps data forever" : ", keeps data " + number(days) + " days";
                }
                return result;
            };
            text("mig-source-info", info(check?.sourceVersion, check?.sourceRetentionDays));
            text("mig-target-info", info(check?.targetVersion, check?.targetRetentionDays));
        }

        function renderError(run, check) {
            const failedCheck = Boolean(check) && !check.ok;
            show("mig-error", run.state === "FAILED");
            if (run.state !== "FAILED") {
                return;
            }
            text("mig-error-title", failedCheck ? "The check found problems. Nothing was copied." :
                "It stopped with an error. Collecting readings carries on. You can start again.");
            fillList("mig-problems", failedCheck ? check.problems : []);
            show("mig-problems", failedCheck);
            text("mig-error-text", failedCheck ? "" : run.error || "");
            show("mig-error-text", !failedCheck);
        }

        // Open while it is the news, one quiet line once a copy has started
        function renderCheck(run, check) {
            show("mig-check", Boolean(check) && check.ok);
            if (!check?.ok) {
                return;
            }
            const details = element("mig-check");
            const mode = run.state === "READY" ? "news" : "quiet";
            if (details.dataset.mode !== mode) {
                details.dataset.mode = mode;
                details.open = mode === "news";
                ["notification", "is-success", "is-light"].forEach((name) => details.classList.toggle(name, mode === "news"));
            }
            const left = check.notCopied.length;
            text("mig-not-copied-count", left > 0 ? "(" + number(left) + " not copied)" : "");
            show("mig-not-copied", left > 0);
            show("mig-all-copied", left === 0);
            fillList("mig-not-copied-list", check.notCopied.map((item) => item.name + ": " + (NOT_COPIED[item.reason] || item.reason)));
        }

        function renderProgress(run) {
            const active = ACTIVE.has(run.state);
            // Both times are from the server clock, so a wrong browser clock does not matter
            const quiet = run.startedAt && run.lastProgressAt ?
                Date.parse(run.startedAt) / 1000 + run.elapsedSeconds - Date.parse(run.lastProgressAt) / 1000 : 0;
            const stalled = active && quiet > STALLED_SECONDS;
            // A check has nothing to count, so it only shows up here when it hangs
            show("mig-progress", run.metricsTotal > 0 || stalled || (active && run.state !== "CHECKING"));
            show("mig-left-box", active);
            show("mig-current-box", active);
            // On a phone the progress has to fit near the top
            document.querySelectorAll("#migration-data .mig-detail").forEach((detail) =>
                detail.classList.toggle("is-hidden-mobile", active));
            const repair = run.direction === "REPAIR";
            const steps = {
                CHECKING: "Checking both servers",
                RUNNING: repair ? "Copying missing readings back" : "Copying to InfluxDB 2.x",
                VERIFYING: "Verifying what was copied",
                DONE: repair ? "Finished copying missing readings back" : "Finished copying to InfluxDB 2.x",
                FAILED: "Stopped before the end"
            };
            text("mig-step", stalled ? "No progress at the moment" : steps[run.state] || "Waiting");
            text("mig-percent", run.percent);
            const bar = element("mig-bar");
            bar.className = "progress " + barColour(run.state, stalled);
            bar.value = run.percent;
            bar.textContent = run.percent + " percent";
            text("mig-points", number(run.pointsDone) + " of " + number(run.pointsTotal));
            text("mig-current", run.currentMetric || "none");
            text("mig-metrics-done", number(run.metricsDone) + " of " + number(run.metricsTotal));
            text("mig-elapsed", duration(run.elapsedSeconds));
            let left = "none";
            if (active) {
                left = run.estimatedSecondsLeft === null ? "not known yet" : "about " + duration(run.estimatedSecondsLeft);
            }
            text("mig-left", left);
            let last = "none";
            if (run.lastProgressAt) {
                last = active ? duration(quiet) + " ago" : when(run.lastProgressAt);
            }
            text("mig-last", last);
            show("mig-stalled", stalled);
        }

        // Rows are changed in place, so that the list does not jump or lose its scroll position while polling
        function renderMetrics(metrics) {
            show("mig-metrics", metrics.length > 0);
            const body = element("mig-metric-rows");
            while (body.rows.length > metrics.length) {
                body.deleteRow(-1);
            }
            const counts = {};
            // What failed or is being copied first, so that it is never out of sight in a long list
            const order = ["FAILED", "COPYING", "WAITING", "VERIFIED"];
            [...metrics].sort((a, b) => order.indexOf(a.status) - order.indexOf(b.status)).forEach((metric, index) => {
                const row = body.rows[index] || body.appendChild(metricRow());
                const [icon, label] = METRIC_STATES[metric.status];
                const [name, state, points] = row.cells;
                counts[label] = (counts[label] || 0) + 1;
                row.classList.toggle("has-text-weight-bold", metric.status === "COPYING");
                const symbol = "fas mr-1 " + icon;
                if (state.firstChild.className !== symbol) {
                    state.firstChild.className = symbol;
                }
                [[name, metric.name], [state.lastChild, label], [points.firstChild, number(metric.pointsDone)],
                    [points.lastChild, "of " + number(metric.pointsTotal)]].forEach(([cell, value]) => {
                    if (cell.textContent !== value) {
                        cell.textContent = value;
                    }
                });
            });
            text("mig-metrics-summary", ["failed", "copying", "waiting", "verified"]
                .filter((label) => counts[label])
                .map((label) => counts[label] + " " + label)
                .join(", "));
        }

        function render(status) {
            const run = status.run;
            const active = ACTIVE.has(run.state);
            if (busy && !active) {
                followUps = 2;
            }
            busy = active;
            offline = false;
            latest = status;
            fast = active || status.rollback.status === "CHECKING";

            show("mig-offline", false);
            text("mig-now", headline(run, status.check));
            text("mig-now-percent", run.state === "RUNNING" || run.state === "VERIFYING" ? ", " + run.percent + " percent" : "");
            renderRollback(status.rollback, status.mirror);
            renderServers(status);
            renderError(run, status.check);
            renderCheck(run, status.check);
            renderProgress(run);
            renderMetrics(run.metrics);
            show("mig-next", run.state === "DONE" && run.direction === "COPY");
            renderButtons();
        }

        // Never leave an old "you can go back" on screen when the application cannot be asked
        function renderOffline(message) {
            offline = true;
            renderReadiness("UNKNOWN");
            text("mig-now", "no answer from the application");
            text("mig-now-percent", "");
            text("mig-rollback-reason", "");
            show("mig-rollback-range", false);
            ["mig-rollback-newest", "mig-rollback-queue", "mig-rollback-checked"].forEach((id) => text(id, "unknown"));
            text("mig-offline-text", message);
            show("mig-offline", true);
            renderButtons();
        }

        function isOpen() {
            return !element("migration-data").classList.contains("is-hidden");
        }

        function schedule() {
            clearTimeout(timer);
            if (!isOpen()) {
                return;
            }
            let delay = SLOW;
            if (offline) {
                delay = AFTER_FAILURE;
            } else if (fast || followUps > 0) {
                delay = FAST;
            }
            timer = setTimeout(poll, delay);
        }

        async function request(method, operation) {
            const number = ++sent;
            const options = {method: method, cache: "no-store", signal: AbortSignal.timeout(15000)};
            if (method === "POST") {
                options.headers = {"X-Solar-Migration": "1"};
            }
            try {
                const response = await fetch(contextPath + "/influx-migration/" + operation, options);
                // 409 means another operation is running, and carries the status as well
                if (!response.ok && response.status !== 409) {
                    throw new Error(String(response.status));
                }
                const status = await response.json();
                if (number > applied) {
                    applied = number;
                    render(status);
                }
            } catch (error) {
                console.log("Migration status error " + error.message);
                if (number > applied) {
                    applied = number;
                    renderOffline(error.message === "404" ?
                        "The migration is switched off in the application now. Reload this page." :
                        "Cannot reach the application. It may be restarting. Trying again.");
                }
            }
        }

        async function poll() {
            clearTimeout(timer);
            if (!isOpen()) {
                return;
            }
            if (followUps > 0) {
                followUps -= 1;
            }
            await request("GET", "status");
            schedule();
        }

        async function post(operation) {
            posting = true;
            renderButtons();
            await request("POST", operation);
            posting = false;
            renderButtons();
            schedule();
        }

        element("migration-event").addEventListener("click", function (event) {
            event.preventDefault();
            switchToTab("main-tab", "migration");
            followUps = 2;
            void poll();
        }, false);
        element("mig-check-button").addEventListener("click", () => post("check"), false);
        element("mig-start-button").addEventListener("click", () => post("start"), false);
        element("mig-repair-button").addEventListener("click", () => post("repair"), false);
        // The keyboard can scroll the list in every browser
        element("mig-metric-scroll").tabIndex = 0;
    };
})();
