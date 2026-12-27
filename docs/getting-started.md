# Getting started with Pipeline DORA Metrics

This guide walks through a first setup and a first check of the figures. The [README](../README.md) is the reference
for every setting, API field and rule.

## Install

Install **Pipeline DORA Metrics** from **Manage Jenkins > Plugins**. It needs Jenkins 2.541.3 or newer. Restart
Jenkins after an update.

The plugin keeps its data in one SQLite file, `pipeline-dora-metrics/metrics.db` in `JENKINS_HOME`. There is no
database or service to set up.

The dashboard is **DORA Metrics** under **Status Information** on the **Manage Jenkins** page, at `/dora-metrics/`
under your Jenkins URL. Each tracked job gets a **DORA Metrics** tab with its own figures for the last 30 days, or fewer
when **Data Retention (days)** keeps fewer.

## The first import

Builds that ran before the install are imported once, about five minutes after the plugin first starts. Until then
the figures cover only builds that finished after the install. While there are none, the four metric cards show N/A
and the job tab counts 0 builds. An administrator who does not want to wait can start the import at once with
**Import history** on the dashboard.

The import reaches back **Build History Import (days)**, 30 days by default, and never past **Data Retention (days)**.
To cover a longer period, raise **Build History Import (days)** under
**Manage Jenkins > System > Pipeline DORA Metrics** and run **Import history**. Builds already recorded are skipped,
so running it again is safe. It can only read the builds Jenkins still keeps on disk.

## Choose what counts as a deployment

The four DORA metrics depend on this choice, so make it before you read them. By default every successful build of
every job counts as a deployment, on every branch, CI and pull request builds included. There are two ways to narrow
it.

### Deploy jobs of their own

When deploys run in jobs of their own, point the job filters at them under
**Manage Jenkins > System > Pipeline DORA Metrics**.

- **Production Job Pattern** is a regex for the full job name, such as `.*-deploy`. The default `.*` tracks every job.
- **Production Folders** adds the jobs in folders such as `deploy/prod`. With the default pattern every job is
  tracked already, so narrow the pattern first.
- **Excluded Job Pattern** leaves jobs out, such as `.*-sandbox`.
- **Track All Branches** unchecked counts only builds on a branch that matches **Production Branch Pattern**,
  `main|master` by default.

Multibranch jobs and freestyle jobs with Git get a branch. A deploy job without SCM has none. Neither has a Pipeline
job that is not multibranch, whether it checks out with the `git` step or reads its Jenkinsfile from SCM. Their
builds count whatever the branch pattern says.

A deploy job that does not check out the code adds deployments but no lead time. Lead time comes only from tracked
jobs that check the change out, so when every tracked job is such a deploy job, Change Lead Time has nothing to
measure and shows N/A.

### Deploy stages in the same jobs as CI

When the same jobs build, test and deploy, check **Count Deployments From a Production Stage**. A deployment is then a
build that ran a stage matching **Production Stage Pattern**. CI and pull request builds that skip the deploy stage
stop counting, and all four metrics follow the deployments.

The default pattern matches a stage name that says deploy, promote, rollout or ship and also prod, production, prd or
live, in any order and any case.

| Stage name | Counts as a deployment |
|---|---|
| Deploy to production | yes |
| prod-deploy | yes |
| Promote to prd | yes |
| Go live deploy | yes |
| Deploy to pre-prod | no |
| Approve prod deploy | no |
| Rollback prod deploy | no |
| Deploy product docs | no |

It misses some names a team may mean as a production deploy. Check yours against these.

- Names in other languages, such as Déploiement en production.
- A name that says release but not deploy, such as Release to production.
- A name with only one of the two words, such as Deploy or prod-eu.
- A name that also names a pre-production stage, such as Deploy to pre-prod and prod.

It also matches some steps around a deploy that say both words, such as Smoke test prod after deploy or Prod deploy
dry-run. Rename those steps, or set a pattern that fits your names. When you check the box, and after you change the
pattern, the form lists the recorded stages it matches.

A freestyle job has no stages, so its builds count when the job name matches the pattern.

Stages with the same name in one build count as attempts of one stage, and one that passed is enough. When a build
deploys to several regions, put the region in each stage name, such as Deploy to production eu, so that a failed
region fails the deployment.

The setting is read when the figures are worked out, so checking or unchecking it recounts past periods at once.
Each new stage name is tested against the pattern once, in the background. Builds not tested yet are left out, and
the dashboard says how many. Once the box is checked, the dashboard shows the pattern in use under the cards. The
dashboard and each job's DORA tab show the share of failed builds as Build Failure Rate under Change Fail Rate.

## Check the figures by hand

The figures are counts and medians over your builds, so a small job can be checked by hand. Pick a job with a few
builds in the last 30 days and open its **DORA Metrics** tab. The job's JSON API lists each build's number, start,
duration and result, and the time of each commit in its changes.

```
<job URL>/api/json?tree=allBuilds[number,timestamp,duration,result,changeSets[items[commitId,timestamp]],changeSet[items[commitId,timestamp]]]
```

`timestamp` is the start in milliseconds, and a build ends at `timestamp` plus `duration`. Depending on the job
type, the commits are under `changeSets` or `changeSet`.

Take a job named `orders-api`. Its build #9 passed, and deployed, before the 30 days began. These are its builds since.

| Build | Started | Ended | Result | Commit times in its changes |
|---|---|---|---|---|
| #10 | Mon 09:50 | Mon 10:00 | SUCCESS | Mon 08:00 |
| #11 | Tue 10:00 | Tue 10:10 | FAILURE | Tue 08:00 |
| #12 | Tue 13:50 | Tue 14:00 | SUCCESS | Tue 13:00 |
| #13 | Wed 10:00 | Wed 10:10 | UNSTABLE | Wed 09:00 |
| #14 | Thu 08:50 | Thu 09:00 | SUCCESS | Thu 08:30 |
| #15 | Fri 10:00 | Fri 10:05 | ABORTED | none |

### Every successful build is a deployment

This is the default.

- **Deployment Frequency** counts the successful builds, #10, #12 and #14. Three over 30 days is 0.1 a day, which
  the card shows as 3.0/month, Medium with the default bands.
- **Change Lead Time** runs for each deployment from the earliest commit of the builds since the previous deployment
  to the end of this one. #10 runs from Mon 08:00 to Mon 10:00, 2 hours. For #12 the builds since #10 are #11 and #12,
  so it runs from Tue 08:00 to Tue 14:00, 6 hours. For #14 they are #13 and #14, from Wed 09:00 to Thu 09:00, 24
  hours. The median of 2, 6 and 24 hours is 6.0h, Elite.
- **Failed Deployment Recovery Time** runs from the start of the first failed build to the end of the next
  successful one.
  #11 started Tue 10:00 and #12 ended Tue 14:00, so it is 4.0h, High. The unstable #13 neither starts nor ends one.
- **Change Fail Rate** is failed builds as a share of successful, unstable and failed ones. One of five is 20.0%,
  Low. The aborted #15 is left out.

### Deployments from a production stage

Now say the job runs Build, Test and a Deploy to production stage behind a `when` condition, and the box is checked.

| Build | Deploy to production | Deployment |
|---|---|---|
| #10 | passed | SUCCESS |
| #11 | did not run, Test failed | none |
| #12 | passed | SUCCESS |
| #13 | passed, Test was unstable | UNSTABLE |
| #14 | skipped by `when`, a CI build | none |
| #15 | did not run | none |

- **Deployment Frequency** counts the successful deployments, #10 and #12. Two over 30 days shows as 2.0/month,
  Medium.
- **Change Lead Time** is 2 hours for #10 and 6 hours for #12, as before. #13's deployment was unstable and #14 did not
  deploy, so their commits wait for the next successful deployment. With an even count the median is the mean of
  the middle two, so 4.0h, Elite.
- **Failed Deployment Recovery Time** has nothing to measure, since no deployment failed. #11 failed before its deploy
  stage, so it is not a deployment. The card shows N/A.
- **Change Fail Rate** is failed deployments as a share of all deployments. None of three failed, so 0.0%, Elite. The
  unstable #13 is one of the three.

A job's first build has no changes to compare, so it adds no lead time. A lead time below zero, from a commit dated
after its build ended, is left out. When your count and the tab differ, first check which builds are deployments.

## Import and retention

**Data Retention (days)**, 365 by default, decides how long the plugin keeps builds. Every hour it deletes older ones
with their stages and commits. Jenkins keeps its own builds, so nothing in Jenkins is lost.

Lowering it changes Deployment Frequency at once, since that counts only the kept days. The other three metrics change
at the next hourly cleanup. The cleanup can also change a lead time inside the kept days, because the earlier builds
that lead time walks back to are gone.

Raising it again does not bring deleted builds back on its own. Run **Import history** after raising it, and the
builds Jenkins still keeps come back, as far back as **Build History Import (days)**.

The file does not shrink after a cleanup. SQLite reuses the space for new builds.

## Backups

Back up `metrics.db` only while Jenkins is stopped. While Jenkins runs, recent writes sit in `metrics.db-wal` next to
it, and a clean stop folds them into `metrics.db`. If `metrics.db-wal` is still there after the stop, copy it with the
backup.

To put a backup in place, stop Jenkins first, and delete the `metrics.db-wal` and `metrics.db-shm` of the old file
before you copy the backup in.

## Local disk only

Keep `metrics.db` on local disk. SQLite's locking is not reliable on a network filesystem such as NFS, and Manage
Jenkins warns when the database is on one. When `JENKINS_HOME` is on network storage, the README's
[How It Works](../README.md#how-it-works) section shows how to move the database to a local directory.

## Read the figures from an MCP client

With the [MCP Server plugin](https://plugins.jenkins.io/mcp-server/), MCP clients can read the same figures through
four read-only tools.

1. Install **MCP Server** from **Manage Jenkins > Plugins**, version 0.231 or later.
2. Create an API token on the **Security** page of the Jenkins user the client acts as.
3. Point the client at `/mcp-server/mcp` under your Jenkins URL. It signs in with HTTP basic authentication, with
   that user name and the API token.
4. Ask for `getDoraOverview`, `getDoraPipelineRankings`, `getDoraStageRankings` or `getDoraTrends`. Each takes
   `days`, or `from` and `to`, and `tz`, as the REST API does. The two ranking tools also take `limit`, and
   `getDoraTrends` takes `job`. They return the same JSON as the REST API, under `result`.

When a tool cannot answer, the tool error gives this plugin's reason, such as a job name that matches nothing or a
database that cannot be read. MCP Server 0.231 puts the name of the error in front of it.
