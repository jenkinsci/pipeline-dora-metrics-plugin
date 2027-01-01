# Pipeline DORA Metrics

A Jenkins plugin that works out the four DORA metrics and other pipeline metrics from the builds Jenkins already runs. It ranks pipelines and stages by failure rate and duration, so failing pipelines and slow stages are easy to find, and charts successful and failed builds by day. Everything stays in a SQLite file in `JENKINS_HOME`, with a REST API and CSV export on top. No external infrastructure required.

![The DORA Metrics dashboard for the last 30 days. Four cards grouped under Throughput and Instability show each metric with its band and a sparkline, with the Build Failure Rate under Change Fail Rate. A line under the cards says that the default Production Stage Pattern decides which builds are deployments, above a chart of successful and failed builds by day and a chart of average build duration](docs/dora-dashboard.png)

## Getting started

1. Install **Pipeline DORA Metrics** from **Manage Jenkins > Plugins**. It needs Jenkins 2.541.3 or newer. Restart Jenkins after an update.
2. Open the dashboard from **DORA Metrics** under **Status Information** on the **Manage Jenkins** page, or at `/dora-metrics/` under your Jenkins URL. Every tracked job also gets a **DORA Metrics** tab.
3. Builds already on disk are imported about five minutes after the plugin first starts. Until then the figures cover only builds that finished after the install, and the four metric cards show N/A while there are none. A notice below the date controls explains the delay until the first import finishes. An administrator can start the import at once with **Import history** on the dashboard.
4. Choose what counts as a deployment under **Manage Jenkins > System > Pipeline DORA Metrics**. By default every successful build of every job counts. Narrow it with the job and branch patterns, or check **Count Deployments From a Production Stage** and set its **Production Stage Pattern** when CI and deploys run in the same jobs.
5. The import reaches back **Build History Import (days)**, 30 by default. To see further back, raise it and run **Import history**.

The [getting started guide](docs/getting-started.md) walks through each step and shows how to check the figures by hand.

## Features

**Four of DORA's Five Metrics**

Named and grouped as in [DORA's guide to the metrics](https://dora.dev/guides/dora-metrics/). The dashboard and the job tab show the first three under Throughput and Change Fail Rate under Instability.

- Deployment Frequency: successful builds of tracked jobs per day of the period, or successful deployments with **Count Deployments From a Production Stage** checked, leaving out the days older than Data Retention
- Change Lead Time: the median time from the earliest commit since the job's previous successful build to the end of the next successful build. With **Count Deployments From a Production Stage** checked, both of those builds are successful deployments
- Failed Deployment Recovery Time: the median time from the start of a job's first failed build to the end of the first newer build that passed. As on the job page, the newest finished build decides, so a failure that finishes after a newer build has passed does not count, and an older build that passes late does not end a newer failure. Unstable and aborted builds neither start nor end it, and a failure not fixed yet is not counted. With **Count Deployments From a Production Stage** checked it runs over deployments instead, as described below, so a build aborted after its deploy stage failed starts it and one aborted after its deploy stages passed ends it. DORA called it time to restore, or MTTR, before its 2023 report
- Change Fail Rate: failed builds as a share of successful, unstable and failed ones. Builds that were aborted or not built are left out. With **Count Deployments From a Production Stage** checked it is failed deployments as a share of all deployments instead, as described below, so an aborted build counts by what its deploy stages did
- Each one rated Elite, High, Medium or Low against thresholds you can change

Both times are medians, so a few very long ones do not decide the figure. With an even count the median is the mean of the middle two. The REST API gives the mean as well.

DORA has a fifth metric, Deployment Rework Rate, the share of deployments that were not planned and were made because of an incident in production. Jenkins cannot tell whether a deployment was planned or what caused it, and counting failed deployments again would only repeat Change Fail Rate, so the plugin leaves it out.

By default every successful build of a tracked job counts as a deployment. With the defaults that is every job on every branch, including CI and pull request builds, so point the job, folder and branch settings below at the jobs that deploy, or check **Count Deployments From a Production Stage** when CI and deploys run in the same jobs.

With **Count Deployments From a Production Stage** checked, a deployment is a build that ran a stage matching **Production Stage Pattern**. Each stage name is tested on its own, never with its parent stage or the job name, so name the deploy stage so it says both what it does and where, such as Deploy to production, or set a pattern that fits your names. The default matches a name that says deploy, promote, rollout or ship and also prod, production, prd or live, in any order and any case, such as Deploy to production, prod-deploy, Promote to prd or Go live deploy. It leaves out names with pre-prod, preprod, non-prod, prod-like or prod mirror in them, undeploy, pre-deploy and post-deploy, names that say approve, verify, rollback, registry or notify, names with the word plan, and a name that says product, such as Deploy product docs. It misses names in other languages, such as Déploiement en production, a name that says only Deploy or only prod-eu, a name that says release but not deploy, such as Release to production, since a step such as Build Production Release builds rather than deploys, and a name such as Deploy to pre-prod and prod that also names a pre-production stage. It also matches some steps around a deploy that say both words, such as Smoke test prod after deploy or Prod deploy dry-run, so name those without deploy or set a pattern that fits your names. The matching stages of a build decide whether it deployed and whether that failed, each stage name on its own. A matching stage that was aborted or not built does not count, so a build with no other matching stage deployed nothing. When a matching stage failed and no other attempt of the same name passed or ended unstable, the deployment failed, so one region that failed fails it even when another region passed, while a deploy stage that passed on a retry has passed. That needs the region in the stage name, since stages with the same name in one build count as attempts of one stage, so in a matrix or in parallel branches that reuse one stage name the deployment passed when any of them passed. A matching stage that ended unstable counts as passed. When every matching stage passed or ended unstable, the deployment has the build's own result, and a build that was aborted or not built after its deploy stages passed deployed successfully, since the change reached production. A build of a job that never recorded a stage, such as a freestyle job, counts when its job name matches the pattern, with the build's own result, so an aborted or not built build of it is not a deployment. Once a job has recorded a stage only its stages count, for its earlier builds too. So a Pipeline build that failed before its first stage deployed nothing, and the figures of a period before the job's first stage can change. All four metrics then follow these deployments. The commits of a build that deployed nothing count toward the next deployment. Change Fail Rate is failed deployments as a share of all deployments, and Failed Deployment Recovery Time runs from the start of a job's first failed deployment to the end of its next successful one, so a CI build that failed or passed in between neither starts nor ends it. The plugin sees only what the pipeline saw, so a deployment that went out green and broke production later counts as a success. The dashboard and each job's DORA tab keep the share of failed builds under the Change Fail Rate card as Build Failure Rate. The setting is read when the figures are worked out, so turning it on or off recounts past periods too, and the dashboard says under the cards which stages count. Expand **Show the default pattern** to see the regular expression. A custom pattern is shown in full.

Deployment Frequency counts the days the history import did not reach as days without deployments. Import more history to cover a longer period. Raising Data Retention does not bring back the builds it already deleted, but **Import history** adds the ones Jenkins still keeps, as far back as **Build History Import (days)**.

Change Lead Time is worked out per job from that job's own changelogs. A deploy job that does not check out the code has no commits, so it counts as deployments but adds no lead time. In the default mode lead time comes from the tracked job that checked the change out. With **Count Deployments From a Production Stage** checked, a lead time ends only at a successful deployment of the same job, so only a job that checks out the code and also deploys adds lead time. A CI job that never deploys adds none, and when no job does both, Change Lead Time shows N/A. A job's first build has no changelog, so it adds no lead time either. A lead time below zero, from a commit dated after its build ended, is left out.

**Build History Import**
- Imports builds already on disk, once, about five minutes after the plugin first starts. Until then the figures cover only builds that finished after the install
- Recovers builds that a job filter excluded at the time, which widening the filter alone cannot do
- Re-runnable on demand from the dashboard by an administrator
- Imported builds get the same stage and commit collection as builds recorded live

**Pipeline Rankings and Stage Analytics**

![The lower part of the dashboard. Two tables list the slowest stages by average duration and the most failing stages by failure rate, each with its runs, above the REST API panel with example requests](docs/dora-rankings-stages.png)

- Slowest pipelines by average duration
- Most failing pipelines by failure rate, only those with a failed build
- Most improved: the biggest drop in average duration against the period of the same length just before, faster jobs only
- Flakiest pipelines: how often the result flips from one finished build to the next, from three builds up
- Slowest stages across all pipelines
- Most failing stages, only those with a failed run
- Stages are grouped by name across pipelines, so the Build stage of every job is one row
- Aborted and not built runs are left out of every ranking, the stage rankings too
- The job tab and the duration chart still count every run

**Per-Job Metrics**

![The DORA Metrics tab of one job for the last 30 days. Cards show total builds, successful and failed builds and average duration, then the four metrics with their bands under Throughput and Instability, with the job's Build Failure Rate under Change Fail Rate, then each stage with its average duration and runs](docs/per-job-dora.png)

- A DORA Metrics tab on every job the settings track, for the last 30 days, or the days **Data Retention (days)** keeps when that is fewer
- Stage breakdown with duration and run counts
- With **Count Deployments From a Production Stage** checked, the job's Build Failure Rate under its Change Fail Rate card

**Dashboard**
- Charts of successful and failed builds by day, and of average build duration in seconds, minutes or hours, whichever suits the slowest day in view
- A sparkline of each DORA metric, day by day, on its card
- Date range picker (7d / 30d / 90d / 180d / 1y / custom dates up to today). The cards, charts, rankings, stage tables and the CSV link all follow it. The page opens on 30d. Every period button fills the date fields with its own days up to today. A button counts back from now in steps of 24 hours, so it also counts the end of the day before the From date, and **Apply** without a change leaves those hours out
- Days are counted in the browser's time zone. When Jenkins does not know that zone, they are counted in Jenkins' zone and the page says so
- Collapsible sections that also work from the keyboard
- Job drill-down links (click any pipeline to see its per-job metrics)
- CSV download from the dashboard, CSV or JSON from `/dora-api/export`
- The selected date range is preserved in the dashboard URL, so reloading or sharing the link keeps the same period.
- Permission-aware: users only see jobs they have access to

**Configuration**

![The Pipeline DORA Metrics section of Manage Jenkins > System. It shows the job pattern, excluded job pattern, folder and branch fields, Track All Branches, Count Deployments From a Production Stage checked, with its pattern and the recorded stages it matches, and Ignore Disabled Pipelines](docs/configuration.png)

![The cloud storage export settings with an export interval, an HTTP endpoint URL and a credentials field, above the open DORA Band Thresholds section with the first Deployment Frequency thresholds](docs/configuration-export.png)

- Production job pattern (regex)
- Excluded job pattern (regex)
- Folder-based job selection
- Branch filtering, off by default
- Deployments counted from a production stage, off by default
- Customizable DORA band thresholds
- Cloud storage export (S3-compatible, HTTP endpoint) with Jenkins Credentials

**Permission-Aware Dashboard**

![The dashboard for a user who is not an administrator, with the user menu open on the name viewer. It has the same cards and charts, and counts only the jobs this user can read](docs/viewer-dashboard.png)

Rankings only show jobs the current user has access to. Users with limited permissions see a filtered view.

**REST API**
```
GET /dora-api/overview?days=30                 The four DORA metrics
GET /dora-api/pipelines?days=30&limit=10       Pipeline rankings
GET /dora-api/stages?days=30&limit=10          Stage rankings
GET /dora-api/trends?days=90&job=my-pipeline   Every day of the period, with builds, average duration and the four DORA metrics
GET /dora-api/export?days=90&format=csv        CSV/JSON bulk export
POST /dora-api/importHistory                   Start a build history import (Administer)
GET /dora-api/importStatus                     Counters for the running or last import, and whether the database works (Administer)
```

Instead of `days`, the endpoints that take it also take `from=YYYY-MM-DD&to=YYYY-MM-DD` for a range of
dates up to today, and `tz` to count days in a time zone, given as a region such as `Europe/Paris`, an offset
such as `+05:30`, or `UTC`. In a URL the `+` is `%2B`, though a plain `+` works too. Every JSON answer with
a period gives the zone it used in `time_zone`, and the rankings give the rows per ranking in `limit`.
`days=N` is the N times 24 hours before now, so `trends` with `days=N` gives N+1 days, the first one partial.

A value that cannot be used gets a 400 with the reason in `error` and the parameter in `parameter`. That is a
`days` or `limit` below 1 or not a whole number, a `from` after `to` or after today, a range given only in part,
a date that isn't one, and a `tz` Java does not know. Abbreviations such as `IST` or `PST` are refused, because
they can mean more than one zone. A value that is only too large is read as the largest allowed, and a JSON answer
says what was used. A CSV export holds only its header and rows, so it cannot say. `days` and a range go up to 3650
days, and `limit` up to 100, or up to **Dashboard Top N** when that is higher. A `to` after today is read as today.

When the database cannot be read, `overview`, `pipelines`, `stages`, `trends` and `export` answer 503 with
`{"error": "The DORA metrics database cannot be read right now. An administrator can see why under Manage Jenkins."}`,
never zeros or an empty list. The answer is the same for every user and names no file and no SQLite error. Try again
once the red alert under Manage Jenkins is gone.

In `overview` the metrics are under `deployment_frequency`, `lead_time`, `mttr` and `change_failure_rate`, and each
one's `name` is the name the dashboard shows. `lead_time` and `mttr` give the median in `raw_value` and the mean of
the same times in `mean_ms`, both in milliseconds. `mean_ms` is null when `raw_value` is.

A metric with nothing to measure has `value` and `band` `N/A` and a `raw_value` of null, never 0, since 0 is a real
Change Lead Time, Failed Deployment Recovery Time or Change Fail Rate. Deployment Frequency has nothing to measure
when no build in the period ended in success, unstable or failure, so builds that were only aborted or not built leave
it N/A too. Builds that all failed still rate it, as Low with the default thresholds. The dashboard cards and the job
tab show it the same way. Over a `from` and `to` range it is per calendar day of the range, so a day of 23 or 25 hours
counts as one.

`overview` also gives `deployments_from`. It is `every_build` when every successful build of a tracked job counts as a
deployment, and `production_stage` when only builds that ran a stage matching **Production Stage Pattern** count. With
`production_stage`, Deployment Frequency is N/A when no such build ran in the period, or while those that ran are not
checked yet, and in `trends` a day's `deployments`, `change_failure_rate`, `lead_time_ms` and `restore_time_ms` follow
deployments while its `total_builds`, `successful`, `failed` and `avg_duration` stay builds. With `production_stage`,
`overview` and `trends` also give `pending_builds` and `stage_names_pending`. Each stage name and job name is checked
against the pattern once, in the background, and `pending_builds` counts the builds whose names are not checked yet.
They are left out of every figure, so counts may be low, and rates and times cover the checked builds only. Besides the
builds of the period, `pending_builds` counts a job's builds since its settling successful deployment before the period
when the job has a successful deployment in it. That is the last successful deployment before the period that was still
the newest finished deployment when it ended, so no newer deployment had already finished; only builds that started
after it can change a recovery in the period. `pending_builds` also counts a job's builds after the period that
finish no later than a successful deployment of the period, since one of those can still decide whether that
deployment fixed anything, and a
recovery it could change is left out. A lead time after a build that is not checked yet is left out, since that
build may have deployed the commits. A recovery after a build that is not checked yet is left out too, since that build
may have started or ended a failure. `stage_names_pending` is true when there are any.

`overview` also gives `build_failure_rate`, failed builds as a share of the builds that ended in success, unstable or
failure. With `every_build` it equals `change_failure_rate`. It is not rated, since DORA's bands rate deployments, so
its `band` is always `N/A`, and its `raw_value` is null only when no build finished.

Each row in `pipelines` has `job`, `value`, `raw_value` and `build_count`, and each row in `stages` has `stage`,
`value`, `raw_value` and `runs`. `value` is text to show, and `raw_value` is the same figure as a number.
In `slowest` it is the average duration in milliseconds. In `most_failing` it is the percent that failed, 0 to 100.
In `flakiest` it is the percent of times the result flipped, 0 to 100. In `most_improved` it is the change in percent,
negative because the job got faster.

Each day in `trends` gives its average build duration in milliseconds, `avg_duration_ms`, and as text in the
format the rankings use, `avg_duration`, such as `12m 30s`. Both are null on a day without builds. Its
`lead_time_ms` and `restore_time_ms` are that day's medians.

`export` reads the builds 1000 at a time and sends each 1000 before it reads the next, so a long period takes little
memory on the controller, and a slow download does not keep a read of the database open. Builds recorded after the
export started are not in it. If reading the first 1000 fails, the export answers 503 as above. If a later read
fails, the export stops after the builds already sent and the controller logs a warning. A JSON export then ends
without its closing brackets, so it does not parse. A CSV export ends after its last complete row.

An export holds builds only, without their stages or commits. Without `days`, or `from` and `to`, it covers 90 days.
`format=csv` gives CSV, and without `format` it is JSON.

The JSON has `period_days`, `time_zone`, `total_builds` and `builds`. Each build has these fields, listed in CSV
column order:

| CSV column | JSON key | Value |
|---|---|---|
| `job_name` | `job` | Name of the job |
| `build_number` | `build` | Build number |
| `timestamp` | `timestamp` | When the build started, in milliseconds since 1970 UTC |
| `duration_ms` | `duration_ms` | Duration in milliseconds. The build ended at `timestamp` plus `duration_ms` |
| `result` | `result` | Result in Jenkins: `SUCCESS`, `UNSTABLE`, `FAILURE`, `ABORTED` or `NOT_BUILT` |
| `trigger_type` | `trigger` | `USER`, `UPSTREAM`, `TIMER`, `SCM`, `REMOTE`, `OTHER` or `UNKNOWN` |
| `branch` | `branch` | Branch name |

A build without a branch or a trigger has an empty cell in the CSV and `null` in the JSON.

**MCP tools**

With the [MCP Server plugin](https://plugins.jenkins.io/mcp-server/) installed, version 0.231 or later, AI agents
connected to Jenkins over MCP can read the same data through four read-only tools:

| Tool | Returns the JSON of | Parameters |
|---|---|---|
| `getDoraOverview` | `/dora-api/overview`, the four DORA metrics with their bands, where deployments come from and the build failure rate | `days` or `from` and `to`, `tz` |
| `getDoraPipelineRankings` | `/dora-api/pipelines`, the slowest, most failing, flakiest and most improved pipelines | `days` or `from` and `to`, `tz`, `limit` |
| `getDoraStageRankings` | `/dora-api/stages`, the slowest and most failing stages | `days` or `from` and `to`, `tz`, `limit` |
| `getDoraTrends` | `/dora-api/trends`, every day of the period with its builds and DORA metrics | `job`, `days` or `from` and `to`, `tz` |

The tools are built from the same code as the endpoints and read `days`, `limit`, `from`, `to` and `tz` the same
way. A value an endpoint refuses with a 400 gets a tool error that holds the same text, and a `days` or `limit` that
is not a whole number never reaches the tool. A few answers differ from the endpoints on purpose. `getDoraTrends`
refuses a period of more than 366 days, so ask for a longer one in parts with `from` and `to`. It also refuses a job
name that matches nothing, for every user, where `/dora-api/trends` gives an administrator a period without builds.
Stage names longer than 200 characters are cut. When the database cannot be read, every tool answers a tool error,
never zeros.

What a refusal says depends on the MCP Server version. With MCP Server 0.231 it carries this plugin's own text after
the name of the error, such as `IllegalArgumentException: No such job ...` or
`StoreUnavailableException: The DORA metrics database cannot be read right now. ...`. With MCP Server 0.245 the same
texts come through as they are, without the name of the error.

A tool runs as the user the MCP client signs in as, usually with an API token, and gets that user's answer. Overall/Read
is required, and a user without it is not shown the tools. Only the jobs that user can read are counted. A job that
doesn't exist and one the user can't read get the same error. What a tool returns, job and stage names included, goes to
the agent that called it and to the model behind it.

The MCP Server plugin is an optional dependency, so nothing changes on a controller without it. Where an MCP Server
plugin older than 0.231 is installed, this plugin won't load until MCP Server is updated. Updating this plugin from the
plugin manager updates such an MCP Server plugin to its latest release as well. Restart Jenkins after updating. Builds
that finish while this plugin is not loaded are not recorded, and Import history adds the ones Jenkins still has within
the import window.

## Limits

- By default every successful build of a tracked job is a deployment, CI and pull request builds included.
- In the default mode Failed Deployment Recovery Time and Change Fail Rate follow builds, not deployments. A failed unit test build is a failed change and starts a recovery.
- Unstable builds and unstable deployments count in Change Fail Rate as changes that did not fail, and not in Deployment Frequency, so a day with only unstable deployments shows 0.0/day.
- Lead time needs a checkout in the same job. With **Count Deployments From a Production Stage** checked, that job has to deploy too. A deploy job that does not check out the code, and the first build of any job, add no lead time.
- Lead time ends when the deploying build ends, not when the change is live in production.
- The default **Production Stage Pattern** goes by words. It misses names in other languages and names such as Release to production.
- The pipeline and stage rankings count failed builds and stages in both modes, not deployments.
- The job, folder and branch filters and the stage setting are read when figures are worked out, so a change applies to past periods too. Builds that finished while the job or folder filters left their job out were never recorded, and only **Import history** adds them.
- The branch filter and the stage setting change only the four DORA metrics and the Build Failure Rate. The rankings, the stage tables and the two build charts do not follow them.
- The dashboard has no job or folder filter. The job tab shows one job over the last 30 days at most, with no date range.
- One controller. Each Jenkins keeps its own figures, and nothing combines them.
- One SQLite file, which belongs on local disk, not on a network filesystem. A backup is safe only while Jenkins is stopped.
- No service or team level, only the dashboard and each job's tab.
- No Deployment Rework Rate, and no input from incident or monitoring tools.
- Builds older than **Data Retention (days)** are deleted for good. **Import history** brings back only builds Jenkins still keeps.
- Cloud export sends builds and stages, no commits, to a storage bucket or an HTTP endpoint. Its first run covers the last day, or the last interval when that is longer.

## How It Works

A `RunListener` records every build of a tracked job when it finishes, Pipeline or not, on a background thread. Data is stored in an embedded SQLite database at `JENKINS_HOME/pipeline-dora-metrics/metrics.db`. No external database setup required.

**Data captured per build:**
- Job name, build number, timestamp, duration, result
- Trigger type: USER, UPSTREAM, TIMER, SCM, REMOTE or OTHER from the first cause, or UNKNOWN when there is none
- Branch name, in full, from the first of `BRANCH_NAME`, `GIT_BRANCH`, `GIT_LOCAL_BRANCH`, `SVN_BRANCH`, `CHANGE_BRANCH` and `BRANCH` that has a value in the build's environment. When none has one, a job in a multibranch project gives its own name
- Duration and result of each pipeline stage that ran, and of each branch of a parallel step, recorded as a stage named like `Branch: linux`. The result is SUCCESS, UNSTABLE, FAILURE, ABORTED or NOT_BUILT. A stage Declarative skipped is not recorded, and a parallel branch that holds nothing but a stage of the same name, as Declarative parallel stages and matrix cells do, is recorded once, as that stage. Any other branch is tested against **Production Stage Pattern** under that name like any stage, so with the default pattern a branch named Deploy to production counts as a deploy stage
- Commit id and time, for lead time. Author names are not kept

Author names an older release stored are cleared the first time the plugin opens its database after Jenkins starts, such as to record a build, show the dashboard or run its hourly task. If the database cannot be written then, the first write that works afterwards clears them, without a restart. If that fails too, they wait for the next start. SQLite can keep their bytes in the file until it reuses that space. To remove them at once, stop Jenkins and run `sqlite3 metrics.db 'VACUUM;'` in the folder that holds it.

**Storage:** about 560 bytes per build with five stages and two commits, measured on a compacted database of 10,000 such builds. Stages and commits are most of it, so a build without them takes less. 100 builds a day come to about 20 MB a year.

| Scale | Builds/day | Storage/year |
|-------|-----------|--------------|
| Small team (10 jobs) | 50 | ~10MB |
| Medium (50 jobs) | 200 | ~41MB |
| Large (200 jobs) | 1000 | ~204MB |
| Enterprise (1000 jobs) | 5000 | ~1GB |

**Keep the database on local disk.** SQLite's locking and syncing are not reliable on network filesystems such as NFS or EFS, and Manage Jenkins shows a warning when the database is on one. If `JENKINS_HOME` is on network storage, stop Jenkins, copy `pipeline-dora-metrics/metrics.db` to a persistent directory on local disk and start Jenkins with `-Dio.jenkins.plugins.dorametrics.store.MetricsStore.directory=/that/directory`, an absolute path. Moving the folder and linking it back works too. The directory has to survive restarts, so not a pod's `emptyDir`. It must be writable only by the user Jenkins runs as. A store that starts empty on a new machine can be refilled with Import history, for the builds Jenkins still has within the import window.

Back up or replace `metrics.db` only while Jenkins is stopped. While it runs, recent writes can still be in `metrics.db-wal` next to it. If that file is still there after Jenkins stops, copy it with the backup, and delete it and `metrics.db-shm` before you put a different `metrics.db` in place, because they belong to the old file.

**A build never waits long for it.** Each finished build is written on a background thread. A build waits up to 5 seconds for its own write, so on healthy storage the data is there when it finishes. Past that it finishes anyway and the write carries on behind it, and builds that finish in the next minute do not wait for their writes at all, so slow storage costs the wait to the builds already waiting, not to every build. Each of those logs a warning, and the builds of the next minute do not. When 1000 builds are already waiting to be written, the next ones are skipped, the log says how many once the writer has caught up, and Import history adds them later. Both numbers are system properties, `io.jenkins.plugins.dorametrics.collectors.RecordingQueue.waitSeconds` and `io.jenkins.plugins.dorametrics.collectors.RecordingQueue.capacity`.

**When the database fails.** If the database cannot be written, because the disk is full, the file or its folder is not writable, another program holds it locked or the file is damaged, builds still finish but are not recorded. Manage Jenkins then shows administrators a red alert with the path, the error, how many builds were not recorded and what to do, and the log has one warning with the details for the whole outage rather than one per build. The alert cannot be dismissed while the database fails. A file or folder made read-only while Jenkins runs may only show at the next start, because the database the plugin already has open still takes writes. A database that could not be opened when Jenkins started is set up by the first write that works, without a restart. If `metrics.db` is moved or deleted while Jenkins runs, reads and writes fail and the alert shows, rather than a new empty database taking its place, and a file moved back is used again with nothing lost. A different file put in its place fails the same way while `metrics.db-wal` next to it is not empty, because that log belongs to the old file. Once that log is gone or empty, the file in its place is used. Once writes work again, the alert turns yellow if builds were missed and keeps their count until Import history has run, which adds the builds Jenkins still keeps within the import window, or an administrator clears it. The count is kept in memory only, so a restart clears it and the yellow alert. The builds stay missing until Import history adds them. While the database fails, the automatic first import waits, and Import history stops at the first read that fails or build it cannot write. `/dora-api/importStatus` gives the state as `database`, with `readable`, `writable` and `builds_not_recorded`. `readable` and `writable` are false from a failed read or write until one works again.

If the database cannot be read, because the file is missing, damaged or not readable, nothing shows zeros in its place. The dashboard and the job tab say the metrics cannot be read and show N/A on every card and in every table, the REST API answers 503 and the MCP tools answer a tool error, the same for every user and without the path or the SQLite error. That tool error carries the text of the 503. Manage Jenkins shows administrators the red alert, saying the database cannot be read, with the path and the error, and the log has one warning for the whole outage rather than one per read. The alert goes once a read works again, at the latest within the hour, when the plugin tries one itself. The scheduled cloud export sends nothing, logs a warning without the details and tries the same builds again within the hour.

### Build history import

Builds are normally recorded by a `RunListener` as they finish, so nothing that ran before
the plugin was installed is in the store. The first time the plugin runs it imports the
builds already on disk, going back **Build History Import (days)**, capped at the retention
window.

It walks every job, reads each job's builds newest first and stops at the cutoff, skips builds that are still
running, and skips builds already recorded rather than rewriting them. Job filters apply
exactly as they do for live builds, so an excluded job stays excluded. Whether the import
has run is stored in the configuration, so a restart does not scan again.

An administrator can run it again from **Import history** on the dashboard. There are two
reasons to. Raising **Build History Import (days)** does not reach back on its own, so a
dashboard asked for a year while only thirty days were imported stays empty behind those
thirty days until the import is run again. Widening a job filter has the same problem: a
build that did not match when it ran was never recorded, and widening the pattern alone
does not bring it back.

Re-running still walks every job and loads every build of a tracked job inside the window; what it skips is
the writing, for builds already recorded. So it is safe to run again, but not free, and on a
large instance it is worth leaving to the window you actually need.

An import can only read what Jenkins still has on disk. A job whose build discarder has
already removed old builds cannot be recovered.

## Configuration

Navigate to **Manage Jenkins > System** and scroll to the **Pipeline DORA Metrics** section.

**Job Filtering:**
- **Production Job Pattern:** Regex to match production jobs (e.g., `production/.*` or `.*-prod.*`). Default: `.*` (all jobs)
- **Excluded Job Pattern:** Regex to exclude jobs (e.g., `.*-test.*|.*sandbox.*`)
- **Ignore Disabled Pipelines:** Leave pipelines that are currently disabled in Jenkins out of DORA metrics, rankings and exports, including builds recorded while they were still active. Off by default. Their history is kept, so re-enabling a pipeline or unchecking the option brings its numbers back. A pipeline counts as disabled when Jenkins reports it as not buildable: disabled by hand, or a multibranch branch or pull request job kept after its branch was deleted. The pipeline's own DORA Metrics tab and `/dora-api/trends?job=` still show its numbers.
- **Production Folders:** Comma-separated Jenkins folder paths (e.g., `production,deploy/prod`)
- **Track All Branches:** On by default. Turn it off to count only builds on a production branch in the four DORA metrics. Builds without a branch still count, such as those of a deploy job without SCM or of a Pipeline job that checks out with the `git` step or reads its Jenkinsfile from SCM.
- **Production Branch Pattern:** Regex for the branches that count when **Track All Branches** is off. Default: `main|master`. Branch names are stored in full, `release/1.2` rather than `1.2`, with only the remote that `GIT_BRANCH` starts with, `refs/heads/` or `refs/remotes/<remote>/` removed, and the pattern has to match the whole name, so use `release/.*` rather than `release`.
- **Count Deployments From a Production Stage:** Unchecked by default, so every successful build of a tracked job is a deployment. Check it when CI or pull request builds run in the same jobs as deploys. Then only builds that ran a stage matching **Production Stage Pattern** are deployments, as described under the metrics above. Unchecking it keeps the pattern for next time. In JCasC it is `deploymentsFromProductionStage`. `true` turns it on and `false` turns it off. Text such as `yes`, `on` or `1` also turns it on, and text such as `no` turns it off. An empty value or a missing key leaves the setting as it is.
- **Production Stage Pattern:** Regex for the name of a stage that deploys to production, shown when **Count Deployments From a Production Stage** is checked. Default: `(?is)(?!.*(pre|non)[-_ .]?prod)(?!.*prod(uction)?[-_ ]?(like|mirror))(?!.*\b(un|pre|post)[-_ ]?deploy)(?!.*\b(approv|plan\b|verif|roll[-_ ]?back|registr|notif))(?=.*(deploy|promot|roll[-_ ]?out|\bship\b))(?=.*(prod(?!uct(?!ion|ie))|\bprd\b|\blive\b)).*`, which ignores case and matches a name that says deploy, promote, rollout or ship and also prod, production, prd or live, in any order, leaving out the names described under the metrics above. It has to match the whole stage name. A stage or job name longer than 256 characters never matches. Testing a name may read up to a million characters of it, counted as the regex steps through it. A name that needs more never matches, and the first one logs a warning for the pattern. Each name is tested once, in the background, after a build is recorded and after the pattern changes, and the answers are kept in the database. Until a build's names are tested it is left out of the figures, and the dashboard, the job tab and the REST API say how many builds that is. A pattern that repeats more than 256 times, such as `x{300}`, that repeats two times or more a part that can match without reading a character, such as `(?:^){2}`, or that has more than 64 ways to match a run of such parts, such as seven `(?:|)` in a row, is refused. The form shows an error for it. Saved anyway from the form, or given by Configuration as Code or a saved file, it is replaced by the default with a warning, as a pattern that is not a valid regex is. When the box is checked, and again after you change the pattern, the form tells an administrator which recorded stages it matches, or that it matches none yet. With the box unchecked, it only checks the regex.

A job is tracked when its full name matches **Production Job Pattern** or sits under one of the **Production Folders**, and does not match **Excluded Job Pattern**. With the default pattern `.*` every job is tracked and the folders add nothing. With a narrower pattern, the folders bring their jobs in on top of it. The filters apply when a build is recorded and again when data is read, so narrowing them hides stored builds without deleting them. `/dora-api/trends?job=` and `getDoraTrends` still show the numbers of a job the filters no longer track, from its stored builds.

**Build History Import:**
The import runs once per instance, the first time version 54 or later runs, not once per
fresh install. An instance that upgrades from an earlier version imports too, roughly five
minutes after that restart. Later upgrades do not import again. Builds already in the store
are skipped, so on an instance that has been collecting for a while the run finds little to do.

- **Build History Import (days):** How much existing build history to import. Default: `30`. Capped at the retention window, so it never imports builds the next cleanup would delete. This is not the same as the dashboard date range: the range only displays what has already been imported, so asking the dashboard for a year while this is set to 30 shows thirty days of data and nothing behind it. The import runs once on its own. To cover more history later, raise this and use **Import history** on the dashboard.

**Data and dashboard:**
- **Data Retention (days):** Builds older than this are deleted, checked every hour. Default: `365`. Lowering it changes Deployment Frequency at once, since it counts only the kept days. The other metrics change at the next cleanup, which can also change a lead time inside the kept days, because the earlier builds it walks back to are gone. The database file keeps its size after a cleanup and reuses the space.
- **Dashboard Top N:** Rows in each ranking on the dashboard, pipelines and stages. Default: `10`. The REST API's `limit` defaults to 10 whatever this is set to.
- **Show Deleted Pipelines in Rankings:** Off by default. When on, the four pipeline rankings also show administrators deleted pipelines, such as branches removed by branch indexing. Such a row has no link, because the job page is gone, and is marked deleted with a date and time in the viewer's time zone. That time is when the plugin set the history aside. It is usually when the job was deleted, but history left from before can also be set aside when a new job takes the name. A pipeline deleted twice shows as two rows. The job filters still apply, **Ignore Disabled Pipelines** does not hide these rows, and they take places in **Dashboard Top N**. Other users never see them. In `/dora-api/pipelines` such a row has `"deleted": true` and `"deleted_at"` in milliseconds, and its `job` name works in `/dora-api/trends?job=`. This option only decides the pipeline rankings. Whether it is on or off, an administrator's DORA figures, trends, stage rankings and exports count the history of deleted pipelines that the job filters track. Other users never get that history.

**Cloud Export:** When enabled, sends the builds finished since the last successful export, with their stages, to an S3-compatible bucket or an HTTP endpoint every **Export Interval (hours)**, default `24`. The first export has no last one to start from, so it sends the builds of the last day, or of the last interval when that is longer, and older history is not exported. Credentials come from the Jenkins credentials store. The snapshot is written to a temporary file next to the database and sent from there, so a long backlog takes little memory. If the builds cannot all be read, nothing is sent, and the same builds are tried again within the hour. A file left there by a controller stopped during an export is removed the next time the database is opened.

**DORA Band Thresholds:** The Elite, High and Medium boundaries for each metric. Below Medium is Low.

| Metric | Elite | High | Medium |
|--------|-------|------|--------|
| Deployment Frequency, per day | 1 or more | 0.142 or more | 0.033 or more |
| Change Lead Time | under 1 day | under 7 days | under 30 days |
| Failed Deployment Recovery Time | under 1 hour | under 1 day | under 7 days |
| Change Fail Rate | 5% or less | 10% or less | 15% or less |

The defaults come from the Elite, High and Medium clusters in [DORA's 2023 report](https://dora.dev/research/2023/dora-report/). The [2024 report](https://dora.dev/research/2024/dora-report/) has the same ranges for Deployment Frequency and Change Lead Time. Its other two metrics cannot serve as edges. High has a 20% Change Fail Rate and Medium 10%, and both recover in less than one day. The [2025 report](https://dora.dev/research/2025/dora-report/) has no Elite, High, Medium or Low levels. Its seven team profiles come from a cluster analysis of eight factors, such as throughput, instability and burnout. Figures 11 to 15 show how teams answered for each metric, which can help to set your own.

A threshold must be a number, and not negative. A Change Fail Rate goes up to 100, and a time up to 9223372036854775 seconds, the most that still counts in milliseconds. The form shows an error for anything else.

JCasC and the saved settings file skip the form, so the plugin checks what they give it. For Deployment Frequency and Change Fail Rate, `NaN` or `Infinity` gets the default, below 0 gets 0, and a rate above 100 gets 100, each with a warning in the Jenkins log. A time threshold has to be a whole number of seconds that fits in a long. Below 0 gets 0 and above the maximum gets the maximum, each with a warning. Anything else, such as `"86400.0"`, `"NaN"` or `99999999999999999999`, becomes 0 in JCasC and is not read from the settings file, which keeps the default, with no warning. A time of 0 means no build reaches that band. A settings file that holds a replaced value logs the warning at every start until the System page is saved.

### Configuration as Code

The settings can also be set with JCasC, under `unclassified` and `doraGlobalConfiguration`:

```yaml
unclassified:
  doraGlobalConfiguration:
    productionJobPattern: ".*-prod"
    excludedJobPattern: ".*-scratch"
    trackAllBranches: false
    productionBranchPattern: "main|release/.*"
    deploymentsFromProductionStage: true
    productionStagePattern: "Deploy to production.*"
    retentionDays: 180
    dfEliteThreshold: "2.0"
    cfrMediumPercent: "20.0"
```

Put decimal thresholds in quotes, as the JCasC export writes them. An unquoted decimal such as `2.0` is skipped without an error.

Thresholds follow the rules above, so `cfrMediumPercent: "NaN"` applies as the default `15.0` with a warning, and an export does not write `NaN`.

A **Production Job Pattern**, **Excluded Job Pattern**, **Production Branch Pattern** or **Production Stage Pattern** that is not a valid regex, from the form, JCasC or the settings file, applies as the default with a warning in the Jenkins log. The dashboard, the REST API and the MCP tools keep working. The dashboard shows the stage pattern in use, and the System page shows the other three.

The export settings can also be configured with Configuration as Code. For HTTP export:

```yaml
unclassified:
  doraGlobalConfiguration:
    historyImportDays: 90
    exportEnabled: true
    exportIntervalHours: 6
    exportStorage:
      httpExportConfig:
        url: "https://metrics.example.com/dora"
        credentialsId: "dora-export"
```

For S3 export:

```yaml
unclassified:
  doraGlobalConfiguration:
    historyImportDays: 90
    exportEnabled: true
    exportIntervalHours: 6
    exportStorage:
      s3ExportConfig:
        endpoint: "https://s3.example.com"
        bucket: "dora"
        credentialsId: "dora-export"
```

The `credentialsId`, when provided, refers to credentials stored in Jenkins. HTTP export credentials are optional. HTTP export supports Secret text (Bearer token) or username/password (Basic authentication). S3 export uses username/password credentials, with the username as the access key ID and the password as the secret access key. Do not put secrets directly in the YAML configuration.

## Architecture

```
io.jenkins.plugins.dorametrics/
├── collectors/
│   ├── BuildDataCollector      # RunListener, hands finished builds to RecordingQueue
│   ├── BuildRecorder           # Records a build with its stages, commits and branch
│   ├── BuildHistoryImporter    # Imports builds already on disk
│   ├── RecordingQueue          # Writes finished builds in the background, a few seconds of waiting at most
│   ├── HistoryImportTask       # Runs the first import, once per instance
│   └── JobRenameListener       # ItemListener, keeps history with renamed and moved jobs, detaches it from deleted ones
├── dora/
│   └── DoraCalculator          # The four DORA metrics, for a period or day by day
├── export/
│   ├── ExportStorageConfig     # Describable base for storage backends
│   ├── S3ExportConfig          # S3-compatible storage (AWS, B2, MinIO)
│   ├── HttpExportConfig        # HTTP endpoint export
│   └── ExportHttp              # Timeouts and the Jenkins proxy for both
├── rankings/
│   └── PipelineRanker          # Pipeline and stage rankings
├── store/
│   ├── MetricsStore            # SQLite database, one shared connection for writes
│   ├── JobScope                # The jobs a read covers, by name
│   ├── StageNameClassifier     # Tests each stage and job name once against Production Stage Pattern, in the background
│   ├── GuardedPattern          # Production Stage Pattern with a cap on how much of a name it reads
│   ├── NetworkStorageMonitor   # Manage Jenkins warning when the database is on network storage
│   ├── StoreHealth             # Whether reads and writes work, and the builds not recorded, in memory
│   ├── StoreUnavailableException # A read that failed, answered as an error rather than as zeros
│   ├── DatabaseHealthMonitor   # Manage Jenkins alert while the database fails and until missed builds are imported
│   ├── MetricsExporter         # Builds snapshots, delegates upload to config
│   ├── MetricsExportTask       # Scheduled export
│   └── MetricsMaintenanceTask  # Hourly retention cleanup
├── ui/
│   ├── DoraApiAction           # REST API at /dora-api/ (auth-protected)
│   ├── DoraMcpTools            # Four of the read endpoints as MCP tools, when the MCP Server plugin is installed
│   ├── DoraDashboardAction     # Dashboard UI at /dora-metrics/
│   ├── DoraDashboardLink       # Entry on the Manage Jenkins page
│   ├── RequestFigures          # The pattern and calculators the figures of one page or answer are worked out with
│   └── JobMetricsAction        # Per-job metrics tab
├── util/
│   ├── BadParameterException   # A request parameter that cannot be used, with the reason and its name
│   ├── DurationFormatter       # Shared duration formatting
│   ├── JsonValues              # A JSON null for a missing value, so the key is kept
│   └── Period                  # The days, or from and to dates, an API request asks for
├── DisabledPipelines           # Which pipelines Jenkins reports as disabled
├── JobFilter                   # Applies the job settings when data is read
├── JobVisibility               # What the current user may see
├── StageNameCheckThread        # Runs the check of Production Stage Pattern the settings form asks for
└── DoraGlobalConfiguration     # Plugin settings
```

## Security

- Read-only API endpoints require Jenkins READ permission
- The MCP tools run as the signed-in MCP user, with the same checks as the read-only API endpoints
- The build history import endpoints require Jenkins ADMINISTER, and starting an import is POST only
- The import status returns counters and the database state only, never job names
- The database alert, with the database path and the SQLite error, is shown to administrators only, and clearing it is POST only and needs ADMINISTER
- When the database cannot be read, the pages, the API and the MCP tools say only that, with no path, SQLite error or stack trace, for every user
- The check of **Production Stage Pattern** is POST only. It names the recorded stages a pattern matches to administrators only, since stage names are build data, and anyone else gets the syntax check alone. The dashboard escapes the pattern it shows
- Every figure, ranking and export covers only the jobs the user may read, from Jenkins' own job list, worked out on each request. Administrators also get the kept history of deleted pipelines, as **Show Deleted Pipelines in Rankings** describes
- Export credentials come from the Jenkins credentials store, encrypted at rest
- SQL queries use parameterized statements (no SQL injection)
- CSV export protects against CSV injection attacks
- SQL ORDER BY clauses are whitelisted (not user-controlled)

## Roadmap

**Planned**
- Additional export backends (GCS, Azure Blob) and IAM role support for S3
- Grafana dashboard template (JSON) that consumes the REST API

**Later**
- Month-over-month comparison view (side-by-side metrics)
- Stage failure heatmap visualization

**Further out**
- Multi-controller aggregation (combine metrics across Jenkins instances)
- Team/group-level DORA metrics (assign jobs to teams)

## Contributing

Issues and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first: it covers how to build and test, what a pull request needs, how releases happen, and the rules for AI-assisted contributions. Coding agents should also read [AGENTS.md](AGENTS.md).

## License

MIT
