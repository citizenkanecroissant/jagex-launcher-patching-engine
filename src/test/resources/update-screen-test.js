// Runs spa/update-screen.js, as it is in the page, with an imitation of the page and of the launcher; see UpdateMessageTest.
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
    replaceChildren(...children) { this.textContent = ""; children.forEach(c => this.append(c)); draws++; }
    animate(frames, options) { return this.animation = { frames, options }; }
}

let file, list, look, draws = 0, reduced = false;
global.window = {};
global.matchMedia = () => ({ matches: reduced });
global.document = { createElement: n => new Element(n), createElementNS: (space, n) => new Element(n) };
global.setInterval = f => { look = f; return 1; };
global.clearInterval = () => {};
const Fe = {
    app: { expandString: () => "3.4.0" },
    fileSystem: { fileExists: path => (path === "list" ? list : file) !== undefined },
    readTextFromFile: (path, use) => use(path === "list" ? list : file),
};
const ref = new Function("Fe", "return " + fs.readFileSync(process.argv[2], "utf8"))(Fe);

const open = () => { const el = new Element("span"); el.textContent = "only text"; ref(el); return el; };
const put = value => { file = typeof value === "string" ? value : JSON.stringify(value); look(); };
const rows = el => {
    const cells = el.children[0].children, out = [];
    assert.equal(cells.length % 3, 0);
    for (let i = 0; i < cells.length; i += 3) {
        const [place, name] = cells[i].children;
        assert.match(place.style.cssText, /width:16px/, "the place of the icon is always there");
        assert.equal(place.textContent, "");
        out.push([place.children[0] ? place.children[0].attributes["aria-label"] : "", name.textContent,
            cells[i + 1].textContent, cells[i + 2].textContent].join("|"));
    }
    return out;
};
const icon = (el, row) => el.children[0].children[row * 3].children[0].children[0];
const screen = (...states) => ({
    launcherState: states[0], step: "Now", engine: { version: "1", next: "2", note: "", state: states[states.length - 1] },
    plugins: states.slice(1, -1).map((state, i) => ({ id: "p" + i, name: "Plugin " + i, version: "1", next: "", note: "note", state })),
});

// Every state has its own shape and label.
let el = open();
assert.equal(el.textContent, "only text", "without a file");
put(screen("downloading", "checking", "failed", "", "ok"));
assert.deepEqual(rows(el), ["Downloading|Jagex Launcher|3.4.0|", "Checking|Plugin 0|1|note", "Failed|Plugin 1|1|note",
    "|Plugin 2|1|note", "OK|Plugin engine|1 \u2192 2|"]);
assert.equal(el.children[1].textContent, "Now");
assert.ok(!el.textContent.includes("only text"));
const shown = [0, 1, 2, 4].map(row => icon(el, row));
assert.equal(new Set(shown.map(svg => svg.children[0].attributes.d)).size, 4);
assert.ok(shown.every(svg => svg.attributes.role === "img"));
assert.deepEqual(shown.map(svg => !!svg.animation), [true, false, false, false], "only the spinner turns");
assert.equal(shown[0].animation.startTime, 0, "it goes on where it was when the rows are drawn again");

// The same file again changes nothing, so the spinner goes on.
const before = draws;
look();
look();
assert.equal(draws, before);
assert.equal(icon(el, 0), shown[0]);
put(screen("ok", "ok", "ok"));
assert.equal(draws, before + 1);
assert.deepEqual(rows(el).map(r => r.split("|")[0]), ["OK", "OK", "OK"]);

// Half a file, or something else, leaves what is there.
const text = el.textContent;
for (const broken of [JSON.stringify(screen("failed", "failed")).slice(0, 60), "", "null", "1", "{\"plugins\":[null]}", "{\"plugins\":5}"]) {
    put(broken);
    assert.equal(el.textContent, text, broken);
    assert.equal(rows(el)[0].split("|")[0], "OK", broken);
}
file = undefined;
look();
assert.equal(el.textContent, text, "the file is gone");

// The file of an older engine, and states that this page does not know.
put({ step: "Old", launcher: "", plugins: [{ id: "a", name: "A", version: "1", next: "", note: "" }], engine: { version: "1", next: "", note: "" } });
assert.deepEqual(rows(el), ["|Jagex Launcher|3.4.0|", "|A|1|", "|Plugin engine|1|"]);
for (const state of ["later", "constructor", "__proto__", 1, null, {}, []]) {
    put(screen(state, state, state));
    assert.deepEqual(rows(el).map(r => r.split("|")[0]), ["", "", ""], String(state));
}
put({ step: "Only this" });
assert.deepEqual(rows(el), ["|Jagex Launcher|3.4.0|"]);

// Text from the file is only text.
put({ ...screen("ok", "ok"), plugins: [{ name: "<img src=x>", version: "<b>", state: "ok" }] });
assert.equal(rows(el)[1], "OK|<img src=x>|<b>|");

// The version of the new launcher comes from its own list of files.
list = "{\"version\":\"3.5.1\"}";
put({ ...screen("downloading", "ok"), list: "list" });
look();
assert.equal(rows(el)[0], "Downloading|Jagex Launcher|3.4.0 \u2192 3.5.1|");

// A player who does not want movement, and a browser that cannot do it.
reduced = true;
el = open();
assert.equal(rows(el)[0].split("|")[0], "Downloading");
assert.equal(icon(el, 0).animation, undefined);
reduced = false;
Element.prototype.animate = undefined;
el = open();
assert.equal(rows(el)[0].split("|")[0], "Downloading");
ref(null);
