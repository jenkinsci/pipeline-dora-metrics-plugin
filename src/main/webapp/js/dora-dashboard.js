// The period on screen: either the last `days` days or the calendar dates `from` to `to`.
var currentRange = { days: 30 };
// Bumped for every change of period, so a slow answer for an earlier choice is dropped.
var requestSeq = 0;
var viewerTz = (function() {
    try { return Intl.DateTimeFormat().resolvedOptions().timeZone || ''; } catch (e) { return ''; }
})();
// The browser's zone once Jenkins has said it does not know it. Days are then counted in Jenkins' zone.
var unknownTz = '';
var reduceMotion = !!(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);

function localDate(d) {
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
}

function toggleSection(header) {
    var body = header.nextElementSibling;
    var chevron = header.querySelector('.dora-chevron');
    var opening = body.classList.contains('collapsed');
    if (opening) {
        body.classList.remove('collapsed');
        body.style.maxHeight = body.scrollHeight + 'px';
        // without an animation there is no transitionend to unpin the height
        if (!parseFloat(getComputedStyle(body).transitionDuration)) body.style.maxHeight = 'none';
    } else {
        // a height of "none" cannot animate, so pin the current one first
        body.style.maxHeight = body.scrollHeight + 'px';
        void body.offsetHeight;
        body.classList.add('collapsed');
        body.style.maxHeight = '0';
    }
    if (chevron) chevron.classList.toggle('collapsed', !opening);
    header.setAttribute('aria-expanded', opening ? 'true' : 'false');
}

function highlightDateButton(btn) {
    document.querySelectorAll('.dora-date-btn').forEach(function(b) {
        b.classList.remove('jenkins-button--primary');
        b.classList.add('jenkins-button--tertiary');
        b.setAttribute('aria-pressed', 'false');
    });
    if (btn) {
        btn.classList.remove('jenkins-button--tertiary');
        btn.classList.add('jenkins-button--primary');
        btn.setAttribute('aria-pressed', 'true');
    }
}

function fillDateFields(days) {
    var today = new Date();
    var toEl = document.getElementById('dora-to');
    var fromEl = document.getElementById('dora-from');

    if (toEl) {
        toEl.value = localDate(today);
    }

    if (fromEl) {
        var start = new Date(today);
        start.setDate(start.getDate() - (days - 1));
        fromEl.value = localDate(start);
    }
}

function setDays(days, btn, skipLoad) {
    currentRange = { days: days };
    highlightDateButton(btn);
    fillDateFields(days);
    updateRangeUrl();

    if (!skipLoad) {
        loadAll();
    }
}

function applyCustomDate() {
    var fromEl = document.getElementById('dora-from');
    var toEl = document.getElementById('dora-to');
    var from = fromEl.value;
    var to = toEl.value;
    var iso = /^\d{4}-\d{2}-\d{2}$/;
    if (!iso.test(from) || !iso.test(to)) {
        setRangeNote('Pick a start and an end date.');
        return;
    }
    if (to < from) { var swap = from; from = to; to = swap; }
    // the server stops a range at today too, so the fields show the days that are counted
    var today = localDate(new Date());
    if (to > today) to = today;
    if (from > today) from = today;
    fromEl.value = from;
    toEl.value = to;
    currentRange = { from: from, to: to };
    highlightDateButton(null);
    updateRangeUrl();
    loadAll();
}

function rangeQuery(range) {
    var q = range.from && range.to
        ? 'from=' + encodeURIComponent(range.from) + '&to=' + encodeURIComponent(range.to)
        : 'days=' + range.days;
    return viewerTz ? q + '&tz=' + encodeURIComponent(viewerTz) : q;
}
function updateRangeUrl() {
    var url = new URL(window.location.href);
    var params = url.searchParams;

    params.delete('days');
    params.delete('from');
    params.delete('to');

    if (currentRange.from && currentRange.to) {
        params.set('from', currentRange.from);
        params.set('to', currentRange.to);
    } else {
        params.set('days', currentRange.days);
    }

    window.history.replaceState(null, '', url);
}
function restoreRangeFromUrl() {
    var params = new URLSearchParams(window.location.search);
    var days = params.get('days');
    var from = params.get('from');
    var to = params.get('to');

    var buttons = document.querySelectorAll('.dora-date-btn[data-days]');
    var defaultButton = Array.from(buttons).find(function(btn) {
        return btn.getAttribute('data-days') === '30';
    });

    if (days !== null) {
        var selectedButton = Array.from(buttons).find(function(btn) {
            return btn.getAttribute('data-days') === days;
        });

        if (selectedButton) {
            setDays(Number(days), selectedButton, true);
            return true;
        }
    }

    if (from && to) {
        var validDate = /^\d{4}-\d{2}-\d{2}$/;
        var start = new Date(from + 'T00:00:00');
        var end = new Date(to + 'T00:00:00');

        if (
            validDate.test(from) &&
            validDate.test(to) &&
            !isNaN(start.getTime()) &&
            !isNaN(end.getTime()) &&
            localDate(start) === from &&
            localDate(end) === to
        ) {
            var today = localDate(new Date());
            if (to < from) {
                var swap = from;
                from = to;
                to = swap;
            }
            // A future start date is unusable.
            if (from > today) {
                setDays(30, defaultButton, true);
                return true;
            }
            // Do not allow the end date to exceed today.
            if (to > today) {
                to = today;
            }

            currentRange = { from: from, to: to };
            document.getElementById('dora-from').value = from;
            document.getElementById('dora-to').value = to;
            highlightDateButton(null);
            updateRangeUrl();
            return true;
        }
    }

    if (days !== null || from !== null || to !== null) {
        setDays(30, defaultButton, true);
        return true;
    }

    return false;
}

function getBaseUrl() {
    var root = document.querySelector('head').getAttribute('data-rooturl') || '';
    return root;
}

function topN() {
    var el = document.querySelector('.dora-dashboard');
    var n = el ? parseInt(el.getAttribute('data-top-n'), 10) : NaN;
    return isNaN(n) ? 10 : n;
}

function getJson(url) {
    return fetch(url, { credentials: 'same-origin' }).then(function(r) {
        if (r.ok) { return r.json(); }
        // a refused parameter comes back as JSON that names it
        return r.json().catch(function() { return null; }).then(function(body) {
            var e = new Error('HTTP ' + r.status + ' for ' + url + (body && body.error ? ': ' + body.error : ''));
            e.parameter = body && body.parameter;
            throw e;
        });
    });
}

// Everything on the page follows the chosen period: the cards, the charts, the sparklines,
// the rankings, the stage tables and the CSV link. On first load the server has already
// rendered the cards and tables for the default period, so only the charts are fetched.
function loadAll(initial) {
    var seq = ++requestSeq;
    var base = getBaseUrl();
    var q = rangeQuery(currentRange);
    var current = function() { return seq === requestSeq; };
    var dashboard = document.querySelector('.dora-dashboard');
    var loads = [];
    var load = function(path, part, label, render) {
        var el = document.querySelector('[data-dora-part="' + part + '"]');
        if (el) el.classList.add('dora-loading');
        loads.push(getJson(base + path).then(function(data) {
            if (!current()) return;
            if (unknownTz && data.time_zone) showZoneNote(data.time_zone);
            render(data);
            markPart(part, label, false);
        }).catch(function(e) {
            if (!current()) return;
            if (e.parameter === 'tz' && viewerTz) {
                // a browser can know a newer zone than Jenkins, so ask again in Jenkins' own zone
                unknownTz = viewerTz;
                viewerTz = '';
                loadAll(initial);
                return;
            }
            console.log('Could not load the ' + label + ':', e);
            markPart(part, label, true);
        }).then(function() {
            if (current() && el) el.classList.remove('dora-loading');
        }));
    };

    var csv = document.getElementById('dora-export-csv');
    if (csv) csv.href = base + '/dora-api/export?format=csv&' + q;
    if (dashboard) dashboard.setAttribute('aria-busy', 'true');

    if (!initial) load('/dora-api/overview?' + q, 'cards', 'cards', function(data) {
        updateKpiCard('df', data.deployment_frequency);
        updateKpiCard('lt', data.lead_time);
        updateKpiCard('mttr', data.mttr);
        updateKpiCard('cfr', data.change_failure_rate);
        var buildRate = document.getElementById('kpi-bfr-value');
        if (buildRate && data.build_failure_rate) buildRate.textContent = data.build_failure_rate.value;
        showRangeNote(data.retention_days);
        showNamesPending(data.pending_builds);
    });

    load('/dora-api/trends?' + q, 'charts', 'charts', function(data) {
        var trends = data.trends || [];
        renderBuildChart(trends);
        renderDurationChart(trends);
        renderSparklines(trends);
    });

    if (!initial) {
        load('/dora-api/pipelines?' + q + '&limit=' + topN(), 'rankings', 'pipeline rankings', function(data) {
            renderPipelineRows('rank-slowest', data.slowest);
            renderPipelineRows('rank-failing', data.most_failing);
            renderPipelineRows('rank-improved', data.most_improved);
            renderPipelineRows('rank-flakiest', data.flakiest);
        });
        load('/dora-api/stages?' + q + '&limit=' + topN(), 'stages', 'stage tables', function(data) {
            renderStageRows('stage-slowest', data.slowest);
            renderStageRows('stage-failing', data.most_failing);
        });
    }

    Promise.all(loads).then(function() {
        if (current() && dashboard) dashboard.removeAttribute('aria-busy');
        // every part now shows the chosen period, so the database could be read after all
        var storeError = document.getElementById('dora-store-error');
        if (current() && !initial && storeError && Object.keys(failedParts).length === 0) storeError.remove();
    });
}

// A part that failed to load may still show an earlier period, so dim it and say so rather
// than let it pass for the period now selected.
var failedParts = {};
function markPart(part, label, failed) {
    if (failed) { failedParts[part] = label; } else { delete failedParts[part]; }
    var el = document.querySelector('[data-dora-part="' + part + '"]');
    if (el) el.classList.toggle('dora-stale', failed);
    var msg = document.getElementById('dora-load-error');
    if (!msg) return;
    var names = Object.keys(failedParts).map(function(k) { return failedParts[k]; });
    var list = names.length > 1 ? names.slice(0, -1).join(', ') + ' and ' + names[names.length - 1] : names[0];
    msg.textContent = names.length
        ? 'Could not load the ' + list + ' for this period. Reload the page to try again.'
        : '';
}

function updateKpiCard(slug, metric) {
    if (!metric) return;
    var value = document.getElementById('kpi-' + slug + '-value');
    if (value) value.textContent = metric.value;
    var band = document.getElementById('kpi-' + slug + '-band');
    if (band) {
        band.textContent = metric.band;
        band.style.backgroundColor = metric.color;
    }
}

var rangeNote = '';
var zoneNote = '';
function setRangeNote(text) {
    rangeNote = text;
    var note = document.getElementById('dora-range-note');
    if (note) note.textContent = [zoneNote, rangeNote].filter(Boolean).join(' ');
}

function showZoneNote(zone) {
    zoneNote = 'Days are counted in the time zone of Jenkins, ' + zone + ', because it does not know yours, ' + unknownTz + '.';
    setRangeNote(rangeNote);
}

// Days older than Data Retention keeps show nothing, so say so when the period reaches that far back.
function showRangeNote(retentionDays) {
    var back = currentRange.from ? daysSince(currentRange.from) : currentRange.days;
    setRangeNote(retentionDays && back > retentionDays
        ? 'Only the last ' + retentionDays + ' days are kept (Data Retention), so earlier days show nothing. '
            + 'Deployment Frequency is per day over those ' + retentionDays + ' days.'
        : '');
    showImprovedNote(retentionDays);
}

// In stage mode the figures leave out the builds whose names are not checked against the
// pattern yet. Say how many.
function showNamesPending(pending) {
    var from = document.getElementById('dora-deployments-from');
    var note = document.getElementById('dora-names-pending');
    if (!from) return;
    if (pending > 0) {
        if (!note) {
            note = document.createElement('div');
            note.id = 'dora-names-pending';
            note.className = 'dora-deployments-from';
            note.setAttribute('role', 'status');
            from.parentNode.insertBefore(note, from.nextSibling);
        }
        note.textContent = pending === 1 ? from.getAttribute('data-pending-one')
            : pending + from.getAttribute('data-pending-many');
    } else if (note) {
        note.parentNode.removeChild(note);
    }
}

// Most Improved compares with the period of the same length just before this one. When that
// reaches past Data Retention there is little or nothing left to compare with, so say so.
function showImprovedNote(retentionDays) {
    var note = document.getElementById('dora-improved-note');
    if (!note) return;
    var length = currentRange.from ? daysSince(currentRange.from) - daysSince(currentRange.to) + 1 : currentRange.days;
    var back = (currentRange.from ? daysSince(currentRange.from) : currentRange.days) + length;
    note.textContent = retentionDays && back > retentionDays
        ? 'Compares with the ' + length + ' days before this period, and Data Retention keeps only '
            + retentionDays + ' days, so there is little or nothing to compare with.'
        : '';
}

// Calendar days from an ISO date to today, both counted, in the viewer's calendar.
function daysSince(isoDate) {
    var p = isoDate.split('-');
    var start = new Date(+p[0], +p[1] - 1, +p[2]);
    var now = new Date();
    var today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
    return Math.round((today - start) / 86400000) + 1;
}

// Each part of a job's full name is its own path part: a multibranch job such as
// "feature%2Fx" has to stay one part, so its "%" is encoded too.
function jobUrl(jobName) {
    return 'job/' + jobName.split('/').map(encodeURIComponent).join('/job/');
}

function cell(row, text) {
    var td = document.createElement('td');
    td.textContent = text;
    row.appendChild(td);
    return td;
}

// Most failing lists only what failed, so an empty one says so rather than looking like missing data
function emptyRow(tbody) {
    var tr = document.createElement('tr');
    var failing = tbody.id === 'rank-failing' || tbody.id === 'stage-failing';
    var td = cell(tr, failing ? 'Nothing failed in this period.' : 'Nothing to list for this period.');
    td.colSpan = 4;
    td.className = 'dora-empty';
    tbody.appendChild(tr);
}

function renderPipelineRows(tbodyId, rows) {
    var tbody = document.getElementById(tbodyId);
    if (!tbody) return;
    tbody.textContent = '';
    if (!rows || !rows.length) { emptyRow(tbody); return; }
    (rows || []).forEach(function(r, i) {
        var tr = document.createElement('tr');
        cell(tr, String(i + 1));
        var td = document.createElement('td');
        if (r.deleted) {
            // A deleted job's kept history has no page to link to. A branch job's name may hold
            // '@' itself, so the name is cut at the whole marker, as JobFilter.originalName does.
            var name = document.createElement('span');
            var marker = r.job.indexOf('@deleted-');
            name.title = r.job;
            name.textContent = marker >= 0 ? r.job.substring(0, marker) : r.job;
            td.appendChild(name);
            // a real space, so the name and the tag read and copy as two words
            td.appendChild(document.createTextNode(' '));
            var tag = document.createElement('span');
            tag.className = 'dora-deleted';
            tag.textContent = deletedLabel(r.deleted_at);
            td.appendChild(tag);
        } else {
            var a = document.createElement('a');
            a.className = 'jenkins-table__link';
            a.href = getBaseUrl() + '/' + jobUrl(r.job) + '/dora-metrics/';
            a.textContent = r.job;
            td.appendChild(a);
        }
        tr.appendChild(td);
        cell(tr, r.value);
        cell(tr, String(r.build_count));
        tbody.appendChild(tr);
    });
}

// When a deleted job's history was set aside, to the minute, in the viewer's time zone like the
// rest of the page, so two deletions of one branch on the same day can be told apart.
function deletedLabel(deletedAt) {
    var ms = Number(deletedAt);
    if (!(ms > 0)) return 'deleted';
    var d = new Date(ms);
    return 'deleted ' + localDate(d) + ' ' + String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}

function renderStageRows(tbodyId, rows) {
    var tbody = document.getElementById(tbodyId);
    if (!tbody) return;
    tbody.textContent = '';
    if (!rows || !rows.length) { emptyRow(tbody); return; }
    (rows || []).forEach(function(r, i) {
        var tr = document.createElement('tr');
        cell(tr, String(i + 1));
        cell(tr, r.stage);
        cell(tr, r.value);
        cell(tr, String(r.runs));
        tbody.appendChild(tr);
    });
}

function dayLabels(trends) {
    return trends.map(function(t) { return t.date.substring(5); });
}

// Axis and legend text in the theme's text colour, so it stays readable in dark themes too.
// Read through an element so the canvas gets a resolved colour rather than a var() expression.
var chartText = (function() {
    try {
        var probe = document.createElement('span');
        probe.style.color = 'var(--text-color)';
        document.body.appendChild(probe);
        var color = getComputedStyle(probe).color;
        probe.remove();
        return color;
    } catch (e) { return ''; }
})();
var chartGrid = 'rgba(128,128,128,0.15)';

function chartConfig(config) {
    if (chartText) config.options.color = chartText;
    var scales = config.options.scales || {};
    Object.keys(scales).forEach(function(axis) {
        if (chartText) scales[axis].ticks = Object.assign({ color: chartText }, scales[axis].ticks);
        if (chartText && scales[axis].title) scales[axis].title = Object.assign({ color: chartText }, scales[axis].title);
    });
    if (reduceMotion) config.options.animation = false;
    return config;
}

function renderBuildChart(trends) {
    var ctx = document.getElementById('chart-builds');
    if (!ctx || typeof Chart === 'undefined') return;
    if (window._buildChart) window._buildChart.destroy();
    var ok = 0, failed = 0;
    trends.forEach(function(t) { ok += t.successful; failed += t.failed; });
    ctx.setAttribute('aria-label', 'Successful and failed builds by day over the selected period, '
        + ok + ' successful and ' + failed + ' failed in all');
    window._buildChart = new Chart(ctx, chartConfig({
        type: 'bar',
        data: {
            labels: dayLabels(trends),
            datasets: [
                { label: 'Successful', data: trends.map(function(t) { return t.successful; }), backgroundColor: 'rgba(26,127,55,0.7)', borderRadius: 2, barPercentage: 0.7 },
                { label: 'Failed', data: trends.map(function(t) { return t.failed; }), backgroundColor: 'rgba(207,34,46,0.7)', borderRadius: 2, barPercentage: 0.7 }
            ]
        },
        options: {
            responsive: true,
            plugins: { legend: { position: 'bottom', labels: { boxWidth: 10, font: { size: 10 } } } },
            scales: { x: { stacked: true, grid: { display: false }, ticks: { font: { size: 9 }, maxRotation: 45 } }, y: { stacked: true, beginAtZero: true, grid: { color: chartGrid }, ticks: { font: { size: 10 } } } }
        }
    }));
}

// The duration chart plots in seconds below 2 minutes, in minutes below 2 hours, else in hours,
// going by the longest daily average in view
var durationUnits = [
    { below: 2 * 60000, ms: 1000, abbr: 's', title: 'Seconds' },
    { below: 2 * 3600000, ms: 60000, abbr: 'min', title: 'Minutes' },
    { ms: 3600000, abbr: 'h', title: 'Hours' }
];

function durationUnit(longestMs) {
    for (var i = 0; i < durationUnits.length - 1; i++) {
        if (longestMs < durationUnits[i].below) return durationUnits[i];
    }
    return durationUnits[durationUnits.length - 1];
}

// The rankings' format with the units spelled out, so a screen reader does not say "m" for minutes
function spokenDuration(ms) {
    var count = function(n, unit) { return n + ' ' + unit + (n === 1 ? '' : 's'); };
    // tenths rounded half up on whole milliseconds, as the formatter's %.1f does, so 1.15 h is not 1.1499 h
    var tenths = function(ms, unitMs, unit) {
        var t = Math.floor((ms + unitMs / 20) / (unitMs / 10));
        var v = t % 10 ? (t / 10).toFixed(1) : String(t / 10);
        return v + ' ' + unit + (v === '1' ? '' : 's');
    };
    ms = Math.floor(ms);
    if (ms < 60000) return count(Math.floor(ms / 1000), 'second');
    if (ms < 3600000) {
        var sec = Math.floor(ms % 60000 / 1000);
        return count(Math.floor(ms / 60000), 'minute') + (sec ? ' ' + count(sec, 'second') : '');
    }
    if (ms < 86400000) return tenths(ms, 3600000, 'hour');
    return tenths(ms, 86400000, 'day');
}

function renderDurationChart(trends) {
    var ctx = document.getElementById('chart-duration');
    if (!ctx || typeof Chart === 'undefined') return;
    if (window._durChart) window._durChart.destroy();
    var builds = 0, totalMs = 0, longestMs = 0;
    trends.forEach(function(t) {
        builds += t.total_builds;
        // whole ms per day, or float error can cut an exact mean 1 ms short below
        totalMs += Math.round(t.avg_duration_ms * t.total_builds);
        if (t.total_builds > 0) longestMs = Math.max(longestMs, t.avg_duration_ms);
    });
    var unit = durationUnit(longestMs);
    // the mean cut to whole ms, as the rankings cut theirs
    ctx.setAttribute('aria-label', 'Average build duration by day over the selected period, '
        + (builds ? spokenDuration(Math.floor(totalMs / builds)) + ' over all ' + builds + (builds === 1 ? ' build' : ' builds') : 'no builds'));
    window._durChart = new Chart(ctx, chartConfig({
        type: 'line',
        data: {
            labels: dayLabels(trends),
            datasets: [{
                label: 'Avg Duration',
                // a day without builds has no duration, not a duration of zero,
                // and a day with builds plots its exact average, unrounded
                data: trends.map(function(t) { return t.total_builds > 0 ? t.avg_duration_ms / unit.ms : null; }),
                borderColor: '#9a6700',
                backgroundColor: 'rgba(154,103,0,0.08)',
                fill: true, tension: 0.3, pointRadius: 2, borderWidth: 1.5, spanGaps: true
            }]
        },
        options: {
            responsive: true,
            plugins: {
                legend: { position: 'bottom', labels: { boxWidth: 10, font: { size: 10 } } },
                // the same text as the rankings, worked out by the server, or the plotted value from an older server
                tooltip: { callbacks: { label: function(item) {
                    var text = trends[item.dataIndex].avg_duration;
                    return 'Avg Duration: ' + (text != null ? text : item.formattedValue + ' ' + unit.abbr);
                } } }
            },
            scales: { x: { grid: { display: false }, ticks: { font: { size: 9 }, maxRotation: 45 } }, y: { beginAtZero: true, grid: { color: chartGrid }, ticks: { font: { size: 10 } }, title: { display: true, text: unit.title, font: { size: 10 } } } }
        }
    }));
}

// Each sparkline plots its own card's metric day by day. Days with nothing to measure
// are gaps rather than zeros.
function renderSparklines(trends) {
    var hours = function(ms) { return ms === null || ms === undefined ? null : ms / 3600000; };
    createSparkline('spark-df', trends.map(function(t) { return t.deployments; }), '#1a7f37');
    createSparkline('spark-lt', trends.map(function(t) { return hours(t.lead_time_ms); }), '#9a6700');
    createSparkline('spark-mttr', trends.map(function(t) { return hours(t.restore_time_ms); }), '#cf222e');
    createSparkline('spark-cfr', trends.map(function(t) { return t.change_failure_rate; }), '#cf222e');
}

function createSparkline(id, data, color) {
    var ctx = document.getElementById(id);
    if (!ctx || typeof Chart === 'undefined') return;
    var labels = data.map(function() { return ''; });
    // Update in place: a sparkline drawn again on its canvas comes back at the canvas's default size
    if (ctx._chart) {
        ctx._chart.data.labels = labels;
        ctx._chart.data.datasets[0].data = data;
        ctx._chart.update();
        return;
    }
    ctx._chart = new Chart(ctx, {
        type: 'line',
        data: {
            labels: labels,
            datasets: [{ data: data, borderColor: color, backgroundColor: color + '15', fill: true, tension: 0.4, pointRadius: 0, borderWidth: 1.5, spanGaps: true }]
        },
        options: { responsive: false, plugins: { legend: { display: false }, tooltip: { enabled: false } }, scales: { x: { display: false }, y: { display: false } }, animation: false }
    });
}

// Init on page load - bind all event handlers
(function() {
    document.querySelectorAll('.dora-date-btn[data-days]').forEach(function(btn) {
        btn.addEventListener('click', function() { setDays(parseInt(this.getAttribute('data-days'), 10), this); });
    });

    var applyBtn = document.getElementById('dora-apply-date');
    if (applyBtn) applyBtn.addEventListener('click', applyCustomDate);

    // The section headers are buttons, so keyboard users get them for free
    document.querySelectorAll('.dora-toggle').forEach(function(header) {
        header.addEventListener('click', function() { toggleSection(this); });
    });
    // Once open, a section grows with whatever is loaded into it later
    document.querySelectorAll('.dora-section-body').forEach(function(body) {
        body.addEventListener('transitionend', function(e) {
            if (e.target === body && e.propertyName === 'max-height' && !body.classList.contains('collapsed')) {
                body.style.maxHeight = 'none';
            }
        });
    });

    // Show the default period in the date fields, in the viewer's own calendar
    var today = new Date();
    var toEl = document.getElementById('dora-to');
    var fromEl = document.getElementById('dora-from');
    if (toEl) { toEl.max = localDate(today); }
    if (fromEl) { fromEl.max = localDate(today); }
    fillDateFields(30);

    ['rank-slowest', 'rank-failing', 'rank-improved', 'rank-flakiest', 'stage-slowest', 'stage-failing'].forEach(function(id) {
        var tbody = document.getElementById(id);
        if (tbody && !tbody.rows.length) emptyRow(tbody);
    });
    var dashboard = document.querySelector('.dora-dashboard');
    showRangeNote(dashboard ? parseInt(dashboard.getAttribute('data-retention-days'), 10) : NaN);

    // Build history import. Only rendered for users who may run it, but the endpoint
    // checks the permission again, so hiding the button is convenience and not security.
    var importBtn = document.getElementById('dora-import-btn');
    if (importBtn) {
        importBtn.addEventListener('click', startImport);
        showRememberedImportSummary();
        // An import may already be running, started automatically or from another tab.
        // Only asked for when the button is there, since the endpoint needs Administer.
        checkImportOnLoad();
    }

    // The rankings rendered with the page show a deleted job's time in UTC. Show it in the
    // viewer's time zone instead, as the rows this script renders do.
    document.querySelectorAll('.dora-deleted[data-deleted-at]').forEach(function(tag) {
        tag.textContent = deletedLabel(tag.getAttribute('data-deleted-at'));
    });

    var restoredFromUrl = restoreRangeFromUrl();

    if (restoredFromUrl) {
        loadAll();
    } else {
        loadAll(true);
    }
})();

// sessionStorage can be unavailable or throw, so never let it break the page.
function rememberImportSummary(text) {
    try { window.sessionStorage.setItem('doraImportSummary', text || ''); } catch (e) { /* ignore */ }
}

function showRememberedImportSummary() {
    var text = null;
    try {
        text = window.sessionStorage.getItem('doraImportSummary');
        if (text !== null) { window.sessionStorage.removeItem('doraImportSummary'); }
    } catch (e) { return; }
    if (text) { setImportStatus(text); }
}

function checkImportOnLoad() {
    var base = getBaseUrl();
    fetch(base + '/dora-api/importStatus')
        .then(function(r) { return r.ok ? r.json() : null; })
        .then(function(data) {
            if (!data || !data.running) { return; }
            setImportStatus(describeImport(data));
            pollImportStatus(base);
        })
        .catch(function() { /* nothing useful to show */ });
}

function setImportStatus(text) {
    var el = document.getElementById('dora-import-status');
    if (el) { el.textContent = text || ''; }
}

function describeImport(data) {
    if (!data) { return ''; }
    if (data.running) {
        return typeof data.recorded === 'undefined'
            ? 'Import running...'
            : 'Import running, ' + data.recorded + ' recorded so far...';
    }
    if (typeof data.recorded === 'undefined') { return ''; }
    if (data.error) { return 'Import failed: ' + data.error; }
    if (data.completed === false) { return 'Import stopped early, ' + data.recorded + ' recorded.'; }
    var text = 'Imported ' + data.recorded + ' build' + (data.recorded === 1 ? '' : 's')
        + ' from ' + data.jobs + ' job' + (data.jobs === 1 ? '' : 's');
    if (data.skipped) { text += ', ' + data.skipped + ' skipped'; }
    if (data.failed) { text += ', ' + data.failed + ' failed'; }
    return text + '.';
}

function pollImportStatus(base) {
    fetch(base + '/dora-api/importStatus')
        .then(function(r) { return r.json(); })
        .then(function(data) {
            setImportStatus(describeImport(data));
            if (data.running) {
                window.setTimeout(function() { pollImportStatus(base); }, 2000);
            } else {
                // Reload so every part of the page, including the server-rendered first
                // view, shows the imported builds. Carry the counters across the reload so
                // they are still readable afterwards.
                rememberImportSummary(describeImport(data));
                window.location.reload();
            }
        })
        .catch(function() { setImportStatus('Could not read import status.'); });
}

function startImport() {
    var base = getBaseUrl();
    dialog.confirm('Import build history?', {
        message: 'This reads builds already on disk and adds any that are missing. '
            + 'Builds already recorded are left alone.'
    }).then(function() {
        var headers = { 'Content-Type': 'application/x-www-form-urlencoded' };
        crumb.wrap(headers);
        setImportStatus('Starting...');
        fetch(base + '/dora-api/importHistory', { method: 'POST', headers: headers })
            .then(function(r) {
                if (r.status === 403) {
                    dialog.alert('Session expired', { message: 'Reload the page and try again.' });
                    setImportStatus('');
                    return null;
                }
                if (!r.ok) { throw new Error('HTTP ' + r.status); }
                return r.json();
            })
            .then(function(data) {
                if (!data) { return; }
                setImportStatus(data.message || 'Import running...');
                pollImportStatus(base);
            })
            .catch(function() { setImportStatus('Could not start the import.'); });
    }, function() { /* cancelled */ });
}
