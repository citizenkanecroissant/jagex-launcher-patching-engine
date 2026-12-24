// Runs the card of spa/update-screen.js, as it is in the page, with an imitation of the page and of the launcher; see
// UpdateMessageTest.
const assert = require("node:assert");
const fs = require("node:fs");

class Element {
    constructor(name) {
        Object.assign(this, { name, children: [], attributes: {}, style: { cssText: "" }, text: "", isConnected: true, parentNode: null });
    }
    set textContent(text) { this.text = String(text); this.children = []; }
    get textContent() { return this.text + this.children.map(c => c.textContent).join(""); }
    setAttribute(name, value) { this.attributes[name] = String(value); }
    append(child) { child.parentNode = this; this.children.push(child); }
    replaceChildren(...children) { this.textContent = ""; children.forEach(c => this.append(c)); }
    remove() { this.parentNode.children = this.parentNode.children.filter(c => c !== this); this.parentNode = null; }
}

const files = {}, timers = new Map(), body = new Element("body"), erased = [];
let now = 1000, count = 0;
Date.now = () => now;
global.window = {};
global.document = { body, createElement: n => new Element(n), createElementNS: (space, n) => new Element(n) };
global.setInterval = f => { timers.set(++count, f); return count; };
global.clearInterval = id => timers.delete(id);
const Fe = {
    app: { expandString: () => "3.5.1" },
    fileSystem: { fileExists: path => path in files, fileErase: path => { erased.push(path); delete files[path]; } },
    readTextFromFile: (path, use) => use(files[path]),
};
const source = fs.readFileSync(process.argv[2], "utf8");
const [, file, notice] = source.match(/,file=("(?:[^"\\]|\\.)*"),notice=("(?:[^"\\]|\\.)*");/).map((text, i) => i ? JSON.parse(text) : text);
assert.match(notice, /update-notice\.json$/);
const start = new Function("Fe", source);
const tick = (millis = 1000) => { now += millis; [...timers.values()].forEach(f => f()); };
const put = value => { files[notice] = typeof value === "string" ? value : JSON.stringify(value); tick(); };
const message = (kind, id, state = "ok") => ({
    kind, id, title: "Title " + id, text: "Text", launcherState: "ok",
    plugins: [{ id: "one", name: "One", version: "1.0.0", next: "1.0.1", note: "note", state }],
    engine: { version: "0.0.6", next: "0.0.7", note: "", state: "ok" },
});
const card = () => { assert.ok(body.children.length < 2, "never two"); return body.children[0]; };
const button = () => card().children.find(c => c.name === "button");

start(Fe);
assert.equal(timers.size, 1);
tick();
assert.equal(card(), undefined, "without a file there is no card");

put(message("ready", "a", "failed"));
const [title, text, table] = card().children;
assert.equal(title.textContent, "Title a");
assert.equal(text.textContent, "Text");
assert.deepEqual(table.children.map(c => c.textContent), ["Jagex Launcher", "3.5.1", "", "One", "1.0.0 \u2192 1.0.1", "note",
    "Plugin engine", "0.0.6 \u2192 0.0.7", ""]);
assert.deepEqual([0, 3, 6].map(i => table.children[i].children[0].children[0].attributes["aria-label"]), ["OK", "Failed", "OK"]);
assert.equal(card().attributes.role, "status");
assert.equal(button().attributes["aria-label"], "Close");

// It stays, and is not drawn again.
const first = card();
tick(3_600_000);
assert.equal(card(), first);

// Half a file, or something else, leaves what is there.
for (const broken of ["{\"id\":", "", "null", "1", "{}", "{\"id\":\"x\"}", "{\"id\":\"x\",\"title\":\"x\",\"plugins\":[null]}"]) {
    put(broken);
    assert.equal(card(), first, broken);
}

// Something newer takes its place, and the player can close that. The file stays: it is still going to be installed.
put(message("ready", "b"));
assert.equal(card().children[0].textContent, "Title b");
button().onclick();
tick();
assert.equal(card(), undefined);
assert.deepEqual(erased, []);

// How it went is there for 20 seconds, and never again.
put(message("done", "c"));
tick(19_000);
assert.ok(card());
tick(2_000);
assert.equal(card(), undefined);
assert.deepEqual(erased, [notice]);
put(message("done", "d"));
button().onclick();
assert.equal(card(), undefined);
assert.equal(erased.length, 2);

// A launcher that cannot delete the file.
Fe.fileSystem.fileErase = () => { throw new Error("no"); };
put(message("done", "e"));
button().onclick();
tick();
assert.equal(card(), undefined);

// When the file goes away, so does the card.
put(message("ready", "f"));
assert.ok(card());
delete files[notice];
tick();
assert.equal(card(), undefined);

// The update screen has its own rows.
put(message("ready", "g"));
const el = new Element("span");
window.updateScreen(el);
tick();
assert.equal(card(), undefined);
el.isConnected = false;
tick();
assert.ok(card());
window.updateScreen(null);

// Text from the file is only text.
put({ ...message("ready", "h"), title: "<img src=x>" });
assert.equal(card().children[0].textContent, "<img src=x>");

// Started twice, or in a launcher where files cannot be read.
start(Fe);
assert.equal(timers.size, 1);
window = {};
timers.clear();
start(null);
assert.equal(timers.size, 0);
