'use strict';

const feeds = document.getElementById('feeds');
const webhooks = document.getElementById('webhooks');
const templates = document.getElementById('templates');
const message = document.getElementById('message');
const configuration = document.getElementById('configuration');
// The header button submits the same form from any tab.
const saveButtons = [document.getElementById('save'), document.getElementById('save-top')];
const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
const webhookSelections = new WeakMap();
// Webhook row -> selected template row (null for the default payload), so renaming a template keeps its endpoints.
const templateSelections = new WeakMap();
const feedTitleLookups = new WeakMap();
const templateVariables = ['feedUrl', 'feedTitle', 'id', 'title', 'link', 'author', 'publishedAt', 'updatedAt',
    'summary', 'content', 'categories', 'iconUrl'];
const templateExamples = {
    json: '{\n  "title": "{{title}}",\n  "url": "{{link}}",\n  "feed": "{{feedTitle}}",\n  "published": "{{publishedAt}}",\n  "icon": "{{iconUrl}}"\n}\n',
    xml: '<?xml version="1.0" encoding="UTF-8"?>\n<entry>\n  <title>{{title}}</title>\n  <link href="{{link}}"/>\n  <feed>{{feedTitle}}</feed>\n  <published>{{publishedAt}}</published>\n  <summary><![CDATA[{{summary}}]]></summary>\n</entry>\n'
};
let lastTemplateBody = null;
let feedIcons = {};
let loaded = false;
let entryOffset = 0;
const entryLimit = 20;
let entryRequest = 0;
const entryFeed = document.getElementById('entry-feed');
const testEndpoint = document.getElementById('test-endpoint');
// Saved webhook URL -> payload template name, for labelling rendered entry payloads.
let savedTemplates = new Map();
const entryRenderers = new Set();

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

function addRow(container, item, isFeed, prepend = false) {
    const row = document.createElement('div');
    row.className = isFeed ? 'row feed-row' : 'row webhook-row';
    if (isFeed) {
        const name = input('Feed name', 'text', item.name || '', 'feed-name');
        name.className = 'name-field';
        const nameInput = name.querySelector('input');
        nameInput.placeholder = 'Optional';
        const nameControl = document.createElement('span');
        nameControl.className = 'name-control';
        const icon = document.createElement('img');
        icon.className = 'feed-row-icon';
        icon.alt = '';
        icon.width = 40;
        icon.height = 40;
        nameControl.append(icon, nameInput);
        name.append(nameControl);
        row.append(name);
    }
    const url = input(isFeed ? 'Feed URL' : 'Webhook URL', 'url', item.url || '', 'url');
    url.querySelector('input').required = true;
    url.className = 'url-field';
    row.append(url);
    if (!isFeed) {
        const body = document.createElement('label');
        body.className = 'template-field';
        body.textContent = 'Payload template';
        const select = document.createElement('select');
        select.className = 'webhook-template';
        select.addEventListener('change', () => {
            templateSelections.set(row, select.value === '' ? null : templates.children[Number(select.value)] || null);
        });
        body.append(select);
        row.append(body);
        templateSelections.set(row, item.template == null ? null : Array.from(templates.children)
            .find(template => template.querySelector('.template-name').value.trim() === item.template) || null);
    }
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
    remove.addEventListener('click', () => {
        if (isFeed) cancelFeedTitle(row);
        row.remove();
        if (isFeed) updateFeedChoices();
    });
    row.append(remove);
    if (isFeed) {
        const notice = document.createElement('p');
        notice.className = 'feed-title-status';
        notice.setAttribute('role', 'status');
        notice.hidden = true;
        row.append(notice);
        // "manual" rows keep their name; changing the URL clears it so the new feed's title replaces the name.
        const state = { manual: Boolean(item.url || item.name), url: null, promise: null, controller: null, version: 0 };
        feedTitleLookups.set(row, state);
        const name = row.querySelector('.feed-name');
        const address = row.querySelector('.url');
        name.addEventListener('input', () => {
            state.manual = true;
            cancelFeedTitle(row);
        });
        address.addEventListener('input', () => {
            state.manual = false;
            if (state.url !== address.value.trim()) cancelFeedTitle(row);
            updateFeedRowIcon(row);
        });
        address.addEventListener('change', () => { lookupFeedTitle(row); });
        updateFeedRowIcon(row);
    } else {
        const selected = new Set(Array.from(feeds.children).filter(feed =>
            item.feedUrls?.includes(feed.querySelector('.url').value.trim())));
        webhookSelections.set(row, { all: item.feedUrls === undefined, feeds: selected });
        const selection = document.createElement('fieldset');
        selection.className = 'feed-selection';
        row.append(selection);
    }
    if (prepend) container.prepend(row);
    else container.append(row);
    updateFeedChoices();
    if (!isFeed) updateTemplateChoices();
    return row;
}

function addTemplate(item) {
    const row = document.createElement('div');
    row.className = 'row template-row';
    const name = input('Template name', 'text', item.name || '', 'template-name');
    name.className = 'name-field';
    const nameInput = name.querySelector('input');
    nameInput.required = true;
    nameInput.maxLength = 100;
    nameInput.placeholder = 'For example: Chat message';
    const format = document.createElement('label');
    format.textContent = 'Format';
    const select = document.createElement('select');
    select.className = 'template-format';
    for (const [value, text] of [['json', 'JSON'], ['xml', 'XML']]) select.append(new Option(text, value));
    select.value = item.format === 'xml' ? 'xml' : 'json';
    format.append(select);
    const preview = document.createElement('button');
    preview.type = 'button';
    preview.textContent = 'Preview';
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'remove';
    remove.textContent = 'Remove';
    remove.setAttribute('aria-label', 'Remove template');
    const bodyLabel = document.createElement('label');
    bodyLabel.className = 'template-body-field';
    bodyLabel.textContent = 'Body';
    const body = document.createElement('textarea');
    body.className = 'template-body';
    body.required = true;
    body.rows = 10;
    body.spellcheck = false;
    body.maxLength = 65536;
    body.value = item.body ?? templateExamples[select.value];
    bodyLabel.append(body);
    const status = document.createElement('p');
    status.className = 'template-preview-status';
    status.setAttribute('role', 'status');
    status.hidden = true;
    const output = document.createElement('pre');
    output.className = 'template-preview';
    output.hidden = true;

    function previewMessage(text, error = false) {
        status.textContent = text;
        status.className = error ? 'template-preview-status error' : 'template-preview-status';
        status.hidden = !text;
    }

    let previousFormat = select.value;
    select.addEventListener('change', () => {
        // Swap the starter example when switching formats, but never replace the user's own body.
        if (!body.value.trim() || body.value === templateExamples[previousFormat]) body.value = templateExamples[select.value];
        previousFormat = select.value;
        previewMessage('');
        output.hidden = true;
    });
    body.addEventListener('focus', () => { lastTemplateBody = body; });
    preview.addEventListener('click', async () => {
        preview.disabled = true;
        previewMessage('Rendering preview...');
        try {
            const result = await api('api/template-preview', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(readTemplate(row))
            });
            previewMessage(result.sample
                ? 'Preview with sample values (no entries have been imported yet):'
                : `Preview with the newest imported entry, "${result.entryTitle}":`);
            output.textContent = `${result.headers.map(header => `${header.name}: ${header.value}`).join('\n')}\n\n${result.body}`;
            output.hidden = false;
        } catch (error) {
            previewMessage(error.message, true);
            output.hidden = true;
        } finally {
            preview.disabled = false;
        }
    });
    remove.addEventListener('click', () => {
        const label = nameInput.value.trim() || 'this template';
        let affected = 0;
        for (const webhook of webhooks.children) {
            if (templateSelections.get(webhook) === row) {
                templateSelections.set(webhook, null);
                affected++;
            }
        }
        row.remove();
        if (lastTemplateBody === body) lastTemplateBody = null;
        updateTemplateChoices();
        if (affected) notify(`${affected === 1 ? 'One endpoint' : `${affected} endpoints`} that used "${label}" will now send the default JSON payload. Save to apply.`);
    });
    row.append(name, format, preview, remove, bodyLabel, templateHeaders(item.headers || []),
        templateAuth(item.username || '', item.password || ''), status, output);
    templates.append(row);
    updateTemplateChoices();
    return row;
}

function templateHeaders(headers) {
    const section = document.createElement('fieldset');
    section.className = 'template-section';
    const legend = document.createElement('legend');
    legend.textContent = 'HTTP headers';
    const list = document.createElement('div');
    list.className = 'header-list';
    const add = document.createElement('button');
    add.type = 'button';
    add.textContent = '+ Add header';
    const hint = document.createElement('p');
    hint.className = 'hint';
    hint.textContent = 'Sent with every request that uses this template. A Content-Type header replaces the format\'s default type.';

    function addHeader(header) {
        const line = document.createElement('div');
        line.className = 'header-line';
        const headerName = document.createElement('input');
        headerName.className = 'header-name';
        headerName.placeholder = 'Header name, e.g. X-Api-Key';
        headerName.setAttribute('aria-label', 'Header name');
        headerName.autocomplete = 'off';
        headerName.spellcheck = false;
        headerName.value = header.name || '';
        const value = document.createElement('input');
        value.className = 'header-value';
        value.placeholder = 'Value';
        value.setAttribute('aria-label', 'Header value');
        value.autocomplete = 'off';
        value.spellcheck = false;
        value.value = header.value || '';
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.className = 'remove';
        remove.textContent = 'Remove';
        remove.setAttribute('aria-label', 'Remove header');
        remove.addEventListener('click', () => line.remove());
        line.append(headerName, value, remove);
        list.append(line);
        return line;
    }

    headers.forEach(addHeader);
    add.addEventListener('click', () => addHeader({}).querySelector('.header-name').focus());
    section.append(legend, list, add, hint);
    return section;
}

function templateAuth(username, password) {
    const section = document.createElement('fieldset');
    section.className = 'template-section';
    const legend = document.createElement('legend');
    legend.textContent = 'Basic authentication';
    const fields = document.createElement('div');
    fields.className = 'auth-fields';
    const user = input('Username', 'text', username, 'template-username');
    const pass = input('Password', 'password', password, 'template-password');
    // Keep browsers from filling in the admin sign-in password.
    user.querySelector('input').autocomplete = 'off';
    pass.querySelector('input').autocomplete = 'new-password';
    fields.append(user, pass);
    const hint = document.createElement('p');
    hint.className = 'hint';
    hint.textContent = 'Leave both empty to send no credentials. Credentials are stored in plain text in rss-to-webhook.json.';
    section.append(legend, fields, hint);
    return section;
}

function updateTemplateChoices() {
    const rows = Array.from(templates.children);
    for (const webhook of webhooks.children) {
        const select = webhook.querySelector('.webhook-template');
        let selected = templateSelections.get(webhook);
        if (selected && !rows.includes(selected)) {
            selected = null;
            templateSelections.set(webhook, null);
        }
        select.replaceChildren(new Option('Default JSON payload', ''));
        rows.forEach((row, index) => {
            const name = row.querySelector('.template-name').value.trim() || `Untitled template ${index + 1}`;
            select.append(new Option(`${name} (${row.querySelector('.template-format').value.toUpperCase()})`, String(index)));
        });
        select.value = selected ? String(rows.indexOf(selected)) : '';
    }
}

function readTemplate(row) {
    const template = {
        name: row.querySelector('.template-name').value.trim(),
        format: row.querySelector('.template-format').value,
        body: row.querySelector('.template-body').value
    };
    const headers = Array.from(row.querySelectorAll('.header-line'), line => ({
        name: line.querySelector('.header-name').value.trim(),
        value: line.querySelector('.header-value').value.trim()
    })).filter(header => header.name || header.value);
    if (headers.length) template.headers = headers;
    const username = row.querySelector('.template-username').value;
    const password = row.querySelector('.template-password').value;
    if (username) template.username = username;
    if (password) template.password = password;
    return template;
}

function readTemplates() {
    return Array.from(templates.children, readTemplate);
}

const variableList = document.getElementById('template-variables');
for (const name of templateVariables) {
    const chip = document.createElement('button');
    chip.type = 'button';
    chip.className = 'variable';
    chip.textContent = `{{${name}}}`;
    chip.addEventListener('click', () => {
        const target = lastTemplateBody?.isConnected ? lastTemplateBody : templates.querySelector('.template-body');
        if (!target) {
            notify('Add a template first, then click a variable to insert it.', true);
            return;
        }
        target.focus();
        target.setRangeText(chip.textContent, target.selectionStart, target.selectionEnd, 'end');
    });
    variableList.append(chip);
}

function titleMessage(row, text, error = false) {
    const notice = row.querySelector('.feed-title-status');
    notice.textContent = text;
    notice.className = error ? 'feed-title-status error' : 'feed-title-status';
    notice.hidden = !text;
}

function cancelFeedTitle(row) {
    const state = feedTitleLookups.get(row);
    state.version++;
    state.controller?.abort();
    state.controller = null;
    state.url = null;
    state.promise = null;
    titleMessage(row, '');
}

function lookupFeedTitle(row) {
    const state = feedTitleLookups.get(row);
    const address = row.querySelector('.url');
    const url = address.value.trim();
    if (state.manual || !url || !address.checkValidity()) return Promise.resolve();
    if (state.url === url && state.promise) return state.promise;
    state.url = url;
    const version = ++state.version;
    const controller = new AbortController();
    state.controller = controller;
    titleMessage(row, 'Looking up feed title...');
    state.promise = (async () => {
        try {
            const result = await api('api/feed-title', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ url }),
                signal: controller.signal
            });
            if (state.version !== version || !row.isConnected || state.manual || address.value.trim() !== url) return;
            if (result.title) {
                row.querySelector('.feed-name').value = result.title;
                titleMessage(row, 'Name set from feed title.');
                updateFeedChoices();
            } else {
                titleMessage(row, 'This feed has no title, so the name was not changed.');
            }
        } catch (error) {
            if (error.name === 'AbortError' || state.version !== version || !row.isConnected) return;
            titleMessage(row, `${error.message}. You can enter a name or save without one.`, true);
        }
    })();
    return state.promise;
}

function updateFeedChoices() {
    const feedRows = Array.from(feeds.children);
    const currentFeeds = new Set(feedRows);
    for (const row of webhooks.children) {
        const selection = webhookSelections.get(row);
        for (const feed of selection.feeds) {
            if (!currentFeeds.has(feed)) selection.feeds.delete(feed);
        }
        const group = row.querySelector('.feed-selection');
        group.replaceChildren();
        const legend = document.createElement('legend');
        legend.textContent = 'Feeds for this endpoint';
        group.append(legend);

        const allLabel = document.createElement('label');
        allLabel.className = 'feed-choice all-feeds';
        const all = document.createElement('input');
        all.type = 'checkbox';
        all.checked = selection.all;
        allLabel.append(all, document.createTextNode('All feeds, including feeds added later'));
        group.append(allLabel);

        const choices = document.createElement('div');
        choices.className = 'feed-choices';
        for (const feed of feedRows) {
            const label = document.createElement('label');
            label.className = 'feed-choice';
            const checkbox = document.createElement('input');
            checkbox.type = 'checkbox';
            checkbox.checked = selection.all || selection.feeds.has(feed);
            const description = document.createElement('span');
            const name = feed.querySelector('.feed-name').value.trim();
            const url = feed.querySelector('.url').value.trim();
            description.textContent = name || url || 'New feed (enter a URL)';
            if (!feed.querySelector('.enabled').checked)
                description.append(document.createTextNode(' (disabled)'));
            if (url) label.title = url;
            checkbox.addEventListener('change', () => {
                if (selection.all) {
                    selection.all = false;
                    selection.feeds = new Set(feedRows);
                    all.checked = false;
                }
                if (checkbox.checked) selection.feeds.add(feed);
                else selection.feeds.delete(feed);
            });
            label.append(checkbox, description);
            updateFeedIcon(label, url);
            choices.append(label);
        }
        if (!feedRows.length) {
            const empty = document.createElement('p');
            empty.className = 'feed-selection-note';
            empty.textContent = 'Add feeds on the RSS & Atom feeds tab to select them here.';
            choices.append(empty);
        }
        all.addEventListener('change', () => {
            selection.all = all.checked;
            if (selection.all) {
                selection.feeds.clear();
                choices.querySelectorAll('input[type="checkbox"]').forEach(checkbox => { checkbox.checked = true; });
            } else {
                selection.feeds = new Set(feedRows);
            }
        });
        group.append(choices);
    }
}

function updateFeedIcon(label, url) {
    const source = feedIcons[url];
    const current = label.querySelector('.feed-icon');
    if (current?.getAttribute('src') === source) return;
    current?.remove();
    if (source) {
        const icon = document.createElement('img');
        icon.className = 'feed-icon';
        icon.alt = '';
        icon.src = source;
        label.insertBefore(icon, label.querySelector('span'));
    }
}

// Shows the cached feed icon, or the application's own icon until one has been imported.
function updateFeedRowIcon(row) {
    const icon = row.querySelector('.feed-row-icon');
    const source = feedIcons[row.querySelector('.url').value.trim()] || 'favicon.ico';
    if (icon.getAttribute('src') !== source) icon.src = source;
}

function refreshFeedIcons(icons) {
    feedIcons = icons;
    const rows = Array.from(feeds.children);
    rows.forEach(updateFeedRowIcon);
    for (const webhook of webhooks.children) {
        webhook.querySelectorAll('.feed-choices label').forEach((label, index) => {
            if (rows[index]) updateFeedIcon(label, rows[index].querySelector('.url').value.trim());
        });
    }
}

function readRows(container, isFeed) {
    return Array.from(container.children, row => {
        const item = { url: row.querySelector('.url').value.trim(), enabled: row.querySelector('.enabled').checked };
        if (isFeed) {
            item.name = row.querySelector('.feed-name').value.trim();
            item.intervalSeconds = Number(row.querySelector('.interval').value);
        } else {
            const selection = webhookSelections.get(row);
            if (!selection.all) {
                item.feedUrls = Array.from(feeds.children)
                    .filter(feed => selection.feeds.has(feed))
                    .map(feed => feed.querySelector('.url').value.trim());
            }
            const template = templateSelections.get(row);
            if (template?.isConnected) item.template = template.querySelector('.template-name').value.trim();
        }
        return item;
    });
}

async function refreshStatus() {
    try {
        const data = await api('api/status');
        refreshFeedIcons(data.feedIcons || {});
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
    function options(select, items, emptyLabel, useNames = false) {
        const selected = select.value;
        select.replaceChildren();
        const empty = document.createElement('option');
        empty.value = '';
        empty.textContent = emptyLabel;
        select.append(empty);
        for (const item of items) {
            const option = document.createElement('option');
            option.value = item.url;
            option.textContent = (useNames && item.name ? item.name : item.url) + (item.enabled ? '' : ' (disabled)');
            option.title = item.url;
            select.append(option);
        }
        select.value = items.some(item => item.url === selected) ? selected : '';
    }
    options(entryFeed, config.feeds, 'All feeds', true);
    options(testEndpoint, config.webhooks, config.webhooks.length ? 'Select an endpoint' : 'Configure an endpoint first');
    options(logEndpoint, config.webhooks, 'All endpoints');
    savedTemplates = new Map(config.webhooks.filter(webhook => webhook.template).map(webhook => [webhook.url, webhook.template]));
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
const settingsDialog = document.getElementById('settings-dialog');
const settingsForm = document.getElementById('settings-form');
const publicUrl = document.getElementById('public-url');

function settingsMessage(text, error = false) {
    const target = document.getElementById('settings-message');
    target.textContent = text;
    target.className = error ? 'error' : 'success';
}

document.getElementById('open-settings').addEventListener('click', async () => {
    settingsMessage('');
    settingsDialog.showModal();
    publicUrl.focus();
    try {
        publicUrl.value = (await api('api/settings')).publicUrl;
    } catch (error) {
        settingsMessage(`Unable to load settings: ${error.message}`, true);
    }
});
document.getElementById('fetch-public-url').addEventListener('click', () => {
    // The admin page is served at the mount root, so its directory is the public URL.
    const url = new URL('.', location.href);
    url.search = '';
    url.hash = '';
    publicUrl.value = url.href;
    publicUrl.focus();
});
document.getElementById('cancel-settings').addEventListener('click', () => settingsDialog.close());
settingsForm.addEventListener('submit', async event => {
    event.preventDefault();
    if (!publicUrl.checkValidity()) {
        publicUrl.reportValidity();
        return;
    }
    const submit = settingsForm.querySelector('[type="submit"]');
    submit.disabled = true;
    try {
        const result = await api('api/settings', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ publicUrl: publicUrl.value.trim() })
        });
        publicUrl.value = result.publicUrl;
        settingsDialog.close();
        notify(result.publicUrl ? `Settings saved. Webhooks will include icon URLs under ${result.publicUrl}` : 'Settings saved. Icon URLs are disabled.');
    } catch (error) {
        settingsMessage(`Save failed: ${error.message}`, true);
    } finally {
        submit.disabled = false;
    }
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
        entryRenderers.clear();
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
            const json = document.createElement('pre');
            details.append(summary, json);
            // Shows what a test send to the selected endpoint would POST, rendered by the server with the saved template.
            let rendered = null;
            const renderPayload = async () => {
                const endpoint = testEndpoint.value;
                const template = savedTemplates.get(endpoint);
                summary.textContent = !endpoint ? 'View JSON payload'
                    : template ? `View "${template}" payload for ${endpoint}` : `View JSON payload for ${endpoint}`;
                if (!endpoint) {
                    rendered = null;
                    json.textContent = JSON.stringify(entry.payload, null, 2);
                    return;
                }
                if (!details.open || rendered === endpoint) return;
                rendered = endpoint;
                json.textContent = 'Rendering...';
                try {
                    const result = await api(`api/entry-request?${new URLSearchParams({ entryId: entry.id, webhookUrl: endpoint })}`);
                    if (rendered !== endpoint) return;
                    json.textContent = result.template
                        ? `${result.headers.map(header => `${header.name}: ${header.value}`).join('\n')}\n\n${result.body}`
                        : result.body;
                } catch (error) {
                    if (rendered !== endpoint) return;
                    rendered = null;
                    json.textContent = `Unable to render payload: ${error.message}`;
                }
            };
            details.addEventListener('toggle', renderPayload);
            entryRenderers.add(renderPayload);
            renderPayload();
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
testEndpoint.addEventListener('change', () => entryRenderers.forEach(render => render()));
feeds.addEventListener('input', updateFeedChoices);
document.getElementById('refresh-entries').addEventListener('click', refreshEntries);
document.getElementById('previous-entries').addEventListener('click', () => {
    entryOffset = Math.max(0, entryOffset - entryLimit);
    refreshEntries();
});
document.getElementById('next-entries').addEventListener('click', () => {
    entryOffset += entryLimit;
    refreshEntries();
});
document.getElementById('add-feed').addEventListener('click', () => addRow(feeds, {}, true, true).querySelector('.url').focus());
document.getElementById('add-webhook').addEventListener('click', () => addRow(webhooks, {}, false));
document.getElementById('add-template').addEventListener('click', () => addTemplate({}).querySelector('.template-name').focus());
templates.addEventListener('input', updateTemplateChoices);
document.getElementById('refresh').addEventListener('click', refreshStatus);
function focusInvalidField() {
    const invalid = configuration.querySelector(':invalid');
    if (invalid) {
        const panel = invalid.closest('[role="tabpanel"]');
        selectTab(document.getElementById(panel.getAttribute('aria-labelledby')));
        invalid.focus();
        invalid.reportValidity();
    }
    return Boolean(invalid);
}

configuration.addEventListener('submit', async event => {
    event.preventDefault();
    if (!loaded || focusInvalidField()) return;
    saveButtons.forEach(button => { button.disabled = true; });
    try {
        while (true) {
            await Promise.all(Array.from(feeds.children, lookupFeedTitle));
            if (focusInvalidField()) return;
            if (Array.from(feeds.children).every(feed => {
                const state = feedTitleLookups.get(feed);
                return state.manual || state.url === feed.querySelector('.url').value.trim();
            })) break;
        }
        const config = await api('api/config', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ feeds: readRows(feeds, true), webhooks: readRows(webhooks, false), templates: readTemplates() })
        });
        updateEntryControls(config);
        notify('Configuration saved. The poller will pick up your changes automatically.');
        await refreshStatus();
        await refreshEntries();
    } catch (error) {
        notify(`Save failed: ${error.message}`, true);
    } finally {
        saveButtons.forEach(button => { button.disabled = false; });
    }
});

async function load() {
    try {
        const config = await api('api/config');
        feeds.replaceChildren();
        webhooks.replaceChildren();
        templates.replaceChildren();
        config.feeds.forEach(feed => addRow(feeds, feed, true));
        // Templates first, so webhook rows can resolve their template by name.
        (config.templates || []).forEach(addTemplate);
        config.webhooks.forEach(webhook => addRow(webhooks, webhook, false));
        updateEntryControls(config);
        loaded = true;
        saveButtons.forEach(button => { button.disabled = false; });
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
