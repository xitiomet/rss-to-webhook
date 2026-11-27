'use strict';

const feeds = document.getElementById('feeds');
const webhooks = document.getElementById('webhooks');
const message = document.getElementById('message');
const configuration = document.getElementById('configuration');
const saveButton = document.getElementById('save');
const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
let loaded = false;
let entryOffset = 0;
const entryLimit = 20;
let entryRequest = 0;
const entryFeed = document.getElementById('entry-feed');
const testEndpoint = document.getElementById('test-endpoint');

function selectTab(selectedTab) {
    for (const tab of tabs) {
        const selected = tab === selectedTab;
        tab.setAttribute('aria-selected', String(selected));
        tab.tabIndex = selected ? 0 : -1;
        document.getElementById(tab.getAttribute('aria-controls')).hidden = !selected;
    }
    const panel = document.getElementById(selectedTab.getAttribute('aria-controls'));
    configuration.hidden = !configuration.contains(panel);
}

tabs.forEach((tab, index) => {
    tab.addEventListener('click', () => selectTab(tab));
    tab.addEventListener('keydown', event => {
        let next;
        if (event.key === 'ArrowRight') next = (index + 1) % tabs.length;
        else if (event.key === 'ArrowLeft') next = (index + tabs.length - 1) % tabs.length;
        else if (event.key === 'Home') next = 0;
        else if (event.key === 'End') next = tabs.length - 1;
        else return;
        event.preventDefault();
        selectTab(tabs[next]);
        tabs[next].focus();
    });
});

function notify(text, error = false) {
    message.textContent = text;
    message.className = error ? 'error' : 'success';
}

async function api(path, options) {
    const response = await fetch(path, options);
    if (response.status === 401) {
        // Session expired or signed out elsewhere: reload to show the sign-in page.
        location.reload();
        throw new Error('Signed out');
    }
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || `Request failed: HTTP ${response.status}`);
    return data;
}

function input(labelText, type, value, className) {
    const label = document.createElement('label');
    label.textContent = labelText;
    const field = document.createElement('input');
    field.type = type;
    field.className = className;
    if (type === 'checkbox') field.checked = value;
    else field.value = value;
    label.append(field);
    return label;
}

function addRow(container, item, isFeed) {
    const row = document.createElement('div');
    row.className = 'row';
    const url = input(isFeed ? 'Feed URL' : 'Webhook URL', 'url', item.url || '', 'url');
    url.querySelector('input').required = true;
    url.className = 'url-field';
    row.append(url);
    if (isFeed) {
        const interval = input('Interval (seconds)', 'number', item.intervalSeconds ?? 900, 'interval');
        const field = interval.querySelector('input');
        field.min = 60;
        field.max = 86400;
        field.step = 1;
        field.required = true;
        row.append(interval);
    }
    const enabled = input('Enabled', 'checkbox', item.enabled !== false, 'enabled');
    enabled.className = 'toggle';
    row.append(enabled);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'remove';
    remove.textContent = 'Remove';
    remove.setAttribute('aria-label', isFeed ? 'Remove feed' : 'Remove webhook');
    remove.addEventListener('click', () => row.remove());
    row.append(remove);
    container.append(row);
}

function readRows(container, isFeed) {
    return Array.from(container.children, row => {
        const item = { url: row.querySelector('.url').value.trim(), enabled: row.querySelector('.enabled').checked };
        if (isFeed) item.intervalSeconds = Number(row.querySelector('.interval').value);
        return item;
    });
}

async function refreshStatus() {
    try {
        const data = await api('api/status');
        document.getElementById('pending').textContent = `${data.pendingCount} queued deliveries`;
        const status = document.getElementById('status');
        status.replaceChildren();
        function line(text, error = false) {
            const item = document.createElement('p');
            item.textContent = text;
            if (error) item.className = 'error';
            status.append(item);
        }
        if (data.error) line(data.error, true);
        for (const [url, feed] of Object.entries(data.feeds)) {
            const checked = feed.lastCheckedAt ? new Date(feed.lastCheckedAt).toLocaleString() : 'not yet checked';
            line(`${url} - ${feed.seenCount} known entries - last checked ${checked}`);
            if (feed.error) line(feed.error, true);
        }
        for (const failure of data.failures) {
            line(`${failure.webhookUrl}: ${failure.error}; retry after ${new Date(failure.nextAttemptAt).toLocaleString()}`, true);
        }
        if (!Object.keys(data.feeds).length) line('No feeds have been scanned yet. Enabled feeds are checked automatically after saving.');
    } catch (error) {
        notify(`Status unavailable: ${error.message}`, true);
    }
}

function entryMessage(text, error = false) {
    const target = document.getElementById('entry-message');
    target.textContent = text;
    target.className = error ? 'error' : 'success';
}

function updateEntryControls(config) {
    function options(select, items, emptyLabel) {
        const selected = select.value;
        select.replaceChildren();
        const empty = document.createElement('option');
        empty.value = '';
        empty.textContent = emptyLabel;
        select.append(empty);
        for (const item of items) {
            const option = document.createElement('option');
            option.value = item.url;
            option.textContent = item.url + (item.enabled ? '' : ' (disabled)');
            select.append(option);
        }
        select.value = items.some(item => item.url === selected) ? selected : '';
    }
    options(entryFeed, config.feeds, 'All feeds');
    options(testEndpoint, config.webhooks, config.webhooks.length ? 'Select an endpoint' : 'Configure an endpoint first');
    options(logEndpoint, config.webhooks, 'All endpoints');
}

const logEndpoint = document.getElementById('log-endpoint');
const logFailed = document.getElementById('log-failed');
const logLimit = 25;
let logOffset = 0;
let logRequest = 0;

function logMessage(text, error = false) {
    const target = document.getElementById('log-message');
    target.textContent = text;
    target.className = error ? 'error' : 'success';
}

async function refreshLog() {
    const request = ++logRequest;
    const query = new URLSearchParams({ offset: logOffset, limit: logLimit });
    if (logEndpoint.value) query.set('webhookUrl', logEndpoint.value);
    if (logFailed.checked) query.set('failed', 'true');
    try {
        const data = await api(`api/deliveries?${query}`);
        if (request !== logRequest) return;
        if (logOffset >= data.total && logOffset > 0) {
            logOffset = Math.max(0, Math.floor((data.total - 1) / logLimit) * logLimit);
            return refreshLog();
        }
        const rows = document.getElementById('log-rows');
        rows.replaceChildren();
        function cell(row, text, className) {
            const td = document.createElement('td');
            td.textContent = text;
            if (className) td.className = className;
            row.append(td);
            return td;
        }
        for (const item of data.deliveries) {
            const row = document.createElement('tr');
            cell(row, new Date(item.at).toLocaleString(), 'nowrap');
            const result = cell(row, '');
            const pill = document.createElement('span');
            pill.className = item.success ? 'pill ok' : 'pill fail';
            pill.textContent = item.statusCode ? `HTTP ${item.statusCode}` : 'Failed';
            result.append(pill);
            if (item.test) {
                const test = document.createElement('span');
                test.className = 'pill test';
                test.textContent = 'Test';
                result.append(test);
            }
            cell(row, item.webhookUrl, 'wrap');
            cell(row, item.title || '(Untitled entry)', 'wrap');
            const details = [`Attempt ${item.attempt}`, `${item.durationMs} ms`, `ID ${item.deliveryId}`];
            if (item.error) details.unshift(item.error);
            const detail = cell(row, details.join(' · '), 'wrap muted');
            if (item.error) detail.classList.add('error');
            rows.append(row);
        }
        if (!data.deliveries.length) {
            const row = document.createElement('tr');
            const td = cell(row, logFailed.checked || logEndpoint.value
                ? 'No webhook calls match these filters.' : 'No webhooks have been triggered yet.', 'empty');
            td.colSpan = 5;
            rows.append(row);
        }
        document.getElementById('log-page').textContent = data.total
            ? `${data.offset + 1}-${data.offset + data.deliveries.length} of ${data.total} calls` : '0 calls';
        document.getElementById('previous-log').disabled = logOffset === 0;
        document.getElementById('next-log').disabled = logOffset + data.deliveries.length >= data.total;
    } catch (error) {
        if (request === logRequest) logMessage(`Unable to load webhook log: ${error.message}`, true);
    }
}

logEndpoint.addEventListener('change', () => { logOffset = 0; refreshLog(); });
logFailed.addEventListener('change', () => { logOffset = 0; refreshLog(); });
document.getElementById('refresh-log').addEventListener('click', refreshLog);
document.getElementById('previous-log').addEventListener('click', () => {
    logOffset = Math.max(0, logOffset - logLimit);
    refreshLog();
});
document.getElementById('next-log').addEventListener('click', () => {
    logOffset += logLimit;
    refreshLog();
});
document.getElementById('logout').addEventListener('click', async () => {
    await fetch('logout', { method: 'POST' });
    location.reload();
});

async function refreshEntries() {
    const request = ++entryRequest;
    const query = new URLSearchParams({ offset: entryOffset, limit: entryLimit });
    if (entryFeed.value) query.set('feedUrl', entryFeed.value);
    try {
        const data = await api(`api/entries?${query}`);
        if (request !== entryRequest) return;
        if (entryOffset >= data.total && entryOffset > 0) {
            entryOffset = Math.max(0, Math.floor((data.total - 1) / entryLimit) * entryLimit);
            return refreshEntries();
        }
        const container = document.getElementById('entries');
        container.replaceChildren();
        for (const entry of data.entries) {
            const card = document.createElement('article');
            card.className = 'entry-card';
            const heading = document.createElement('h3');
            heading.textContent = entry.payload.title || '(Untitled entry)';
            const meta = document.createElement('p');
            const published = entry.payload.publishedAt || entry.payload.updatedAt;
            meta.textContent = `${entry.payload.feedTitle || entry.feedUrl} - ${published ? new Date(published).toLocaleString() : 'No publication date'}`;
            const details = document.createElement('details');
            const summary = document.createElement('summary');
            summary.textContent = 'View JSON payload';
            const json = document.createElement('pre');
            json.textContent = JSON.stringify(entry.payload, null, 2);
            details.append(summary, json);
            const test = document.createElement('button');
            test.type = 'button';
            test.textContent = 'Test send';
            test.addEventListener('click', async () => {
                const endpoint = testEndpoint.value;
                if (!endpoint) {
                    entryMessage('Select a test endpoint first.', true);
                    testEndpoint.focus();
                    return;
                }
                test.disabled = true;
                entryMessage(`Sending "${entry.payload.title || entry.payload.id}" to ${endpoint}...`);
                try {
                    const result = await api('api/test-send', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ entryId: entry.id, webhookUrl: endpoint })
                    });
                    entryMessage(`Test delivered to ${endpoint}: HTTP ${result.statusCode}. Automatic delivery state is unchanged.`);
                } catch (error) {
                    entryMessage(error.message, true);
                } finally {
                    test.disabled = false;
                    refreshLog();
                }
            });
            card.append(heading, meta, details, test);
            container.append(card);
        }
        if (!data.entries.length) container.textContent = 'No imported entries yet. Enable a feed and wait for its first successful scan.';
        document.getElementById('entry-page').textContent = data.total
            ? `${data.offset + 1}-${data.offset + data.entries.length} of ${data.total} entries` : '0 entries';
        document.getElementById('previous-entries').disabled = entryOffset === 0;
        document.getElementById('next-entries').disabled = entryOffset + data.entries.length >= data.total;
    } catch (error) {
        if (request === entryRequest) entryMessage(`Unable to load entries: ${error.message}`, true);
    }
}

entryFeed.addEventListener('change', () => { entryOffset = 0; refreshEntries(); });
document.getElementById('refresh-entries').addEventListener('click', refreshEntries);
document.getElementById('previous-entries').addEventListener('click', () => {
    entryOffset = Math.max(0, entryOffset - entryLimit);
    refreshEntries();
});
document.getElementById('next-entries').addEventListener('click', () => {
    entryOffset += entryLimit;
    refreshEntries();
});
document.getElementById('add-feed').addEventListener('click', () => addRow(feeds, {}, true));
document.getElementById('add-webhook').addEventListener('click', () => addRow(webhooks, {}, false));
document.getElementById('refresh').addEventListener('click', refreshStatus);
configuration.addEventListener('submit', async event => {
    event.preventDefault();
    if (!loaded) return;
    const invalid = configuration.querySelector(':invalid');
    if (invalid) {
        const panel = invalid.closest('[role="tabpanel"]');
        selectTab(document.getElementById(panel.getAttribute('aria-labelledby')));
        invalid.focus();
        invalid.reportValidity();
        return;
    }
    saveButton.disabled = true;
    try {
        const config = await api('api/config', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ feeds: readRows(feeds, true), webhooks: readRows(webhooks, false) })
        });
        updateEntryControls(config);
        notify('Configuration saved. The poller will pick up your changes automatically.');
        await refreshStatus();
        await refreshEntries();
    } catch (error) {
        notify(`Save failed: ${error.message}`, true);
    } finally {
        saveButton.disabled = false;
    }
});

async function load() {
    try {
        const config = await api('api/config');
        feeds.replaceChildren();
        webhooks.replaceChildren();
        config.feeds.forEach(feed => addRow(feeds, feed, true));
        config.webhooks.forEach(webhook => addRow(webhooks, webhook, false));
        updateEntryControls(config);
        loaded = true;
        saveButton.disabled = false;
        api('api/session').then(session => { document.getElementById('logout').hidden = !session.passwordProtected; })
            .catch(() => {});
        await refreshStatus();
        await refreshEntries();
        await refreshLog();
    } catch (error) {
        notify(`Unable to load configuration. Reload to try again: ${error.message}`, true);
    }
}

load();
setInterval(() => { refreshStatus(); refreshLog(); }, 10000);
