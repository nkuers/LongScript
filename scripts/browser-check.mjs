import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {mkdir, readFile, readdir} from "node:fs/promises";
import path from "node:path";
import {setTimeout as delay} from "node:timers/promises";

const [browserPath, profile, baseUrl, sample, mode, downloads, invalidSample, oversizeSample] = process.argv.slice(2);
const responseTimeout = Number(process.env.LONGSCRIPT_BROWSER_TIMEOUT_MS || 190_000);
const pauseUntil = async (probe, timeoutMs) => {
    const deadline = performance.now() + timeoutMs;
    do {
        const result = await probe();
        if (result) return result;
        await delay(50);
    } while (performance.now() < deadline);
    throw new Error("Timed out waiting for the browser or application");
};

class DevTools {
    constructor(socket) {
        this.socket = socket;
        this.id = 0;
        this.pending = new Map();
        this.posts = 0;
        socket.onclose = () => {
            for (const waiter of this.pending.values()) {
                clearTimeout(waiter.timeout);
                waiter.reject(new Error("DevTools socket closed"));
            }
            this.pending.clear();
        };
        socket.onmessage = ({data}) => {
            const message = JSON.parse(data);
            if (message.method === "Network.requestWillBeSent") {
                const {url, method} = message.params.request;
                if (url === baseUrl + "/api/transcriptions" && method === "POST") this.posts++;
            }
            const waiter = this.pending.get(message.id);
            if (!waiter) return;
            this.pending.delete(message.id);
            clearTimeout(waiter.timeout);
            if (message.error) waiter.reject(new Error(message.error.message));
            else waiter.resolve(message.result);
        };
    }

    send(method, params = {}) {
        const id = ++this.id;
        return new Promise((resolve, reject) => {
            const timeout = setTimeout(() => {
                this.pending.delete(id);
                reject(new Error(method + " timed out"));
            }, 6000);
            this.pending.set(id, {resolve, reject, timeout});
            this.socket.send(JSON.stringify({id, method, params}));
        });
    }

    async evaluate(expression) {
        const {result, exceptionDetails} = await this.send("Runtime.evaluate", {
            expression, returnByValue: true
        });
        if (exceptionDetails) throw new Error("Page script evaluation failed");
        return result.value;
    }

    async selectFile(filePath) {
        const {root} = await this.send("DOM.getDocument");
        const {nodeId} = await this.send("DOM.querySelector", {nodeId: root.nodeId, selector: "#file"});
        await this.send("DOM.setFileInputFiles", {nodeId, files: [filePath]});
    }

    async click(selector) {
        const point = await this.evaluate(`(() => {
            const element = document.querySelector(${JSON.stringify(selector)});
            element.scrollIntoView({block: 'nearest'});
            const bounds = element.getBoundingClientRect();
            return {x: bounds.x + bounds.width / 2, y: bounds.y + bounds.height / 2};
        })()`);
        await this.send("Input.dispatchMouseEvent", {...point, type: "mousePressed", button: "left", clickCount: 1});
        await this.send("Input.dispatchMouseEvent", {...point, type: "mouseReleased", button: "left", clickCount: 1});
    }
}

await mkdir(profile, {recursive: true});
const browser = spawn(browserPath, [
    "--headless=new", "--no-first-run", "--no-default-browser-check", "--disable-background-networking",
    "--disable-gpu",
    "--remote-debugging-port=0", "--user-data-dir=" + profile, "about:blank"
], {windowsHide: true, stdio: "ignore"});
let launchError;
browser.on("error", error => { launchError = error; });
let devTools;
let measurement;
let downloadCount = 0;
let staleCleared = null;
let failureUiRecovered = null;
let oversizeBlocked = null;
let failure;
try {
    const port = await pauseUntil(async () => {
        if (launchError) throw launchError;
        if (browser.exitCode) throw new Error("Browser exited during startup with code " + browser.exitCode);
        try {
            return (await readFile(path.join(profile, "DevToolsActivePort"), "utf8")).split(/\r?\n/)[0];
        } catch (error) {
            if (error.code !== "ENOENT") throw error;
            return null;
        }
    }, 15_000);
    const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
    const target = targets.find(candidate => candidate.type === "page");
    assert(target, "No browser page");
    const socket = new WebSocket(target.webSocketDebuggerUrl);
    await new Promise((resolve, reject) => {
        const timeout = setTimeout(() => reject(new Error("DevTools socket timed out")), 6000);
        socket.addEventListener("open", () => { clearTimeout(timeout); resolve(); }, {once: true});
        socket.addEventListener("error", () => { clearTimeout(timeout); reject(new Error("DevTools socket failed")); }, {once: true});
    });
    devTools = new DevTools(socket);
    await devTools.send("Network.enable");
    await devTools.send("Page.navigate", {url: baseUrl + "/"});
    await pauseUntil(() => devTools.evaluate("document.querySelector('#mode')?.dataset.mode"), 12_000);
    assert.equal(await devTools.evaluate("document.querySelector('#mode').dataset.mode"), mode);
    if (oversizeSample) {
        await devTools.selectFile(oversizeSample);
        await devTools.click("#start");
        assert(await devTools.evaluate(`!document.querySelector('#error').hidden
            && document.querySelector('#error').textContent.includes('文件大小超过当前版本限制')
            && !document.querySelector('#upload').dataset.measurement
            && document.querySelector('#result').hidden`), "Expected upload size error before sending a request");
        assert.equal(devTools.posts, 0, "An oversized file must not submit a transcription");
        oversizeBlocked = true;
    }
    await devTools.selectFile(sample);
    await pauseUntil(() => devTools.evaluate("!document.querySelector('#start').disabled"), 3000);
    await devTools.click("#start");
    await devTools.evaluate("document.querySelector('#start').click(); true");
    measurement = await pauseUntil(() => devTools.evaluate("JSON.parse(document.querySelector('#upload').dataset.measurement || 'null')"), responseTimeout);
    assert.equal(devTools.posts, 1, "One upload after two immediate clicks");
    if (measurement.success) {
        const text = await devTools.evaluate("document.querySelector('#preview').textContent");
        assert(text.trim(), "Empty preview");
        for (let index = 1; index <= 3; index++) {
            const directory = path.join(downloads, String(index));
            await mkdir(directory, {recursive: true});
            await devTools.send("Browser.setDownloadBehavior", {behavior: "allow", downloadPath: directory});
            await devTools.click("#download");
            await pauseUntil(async () => (await readdir(directory)).includes("transcript.txt"), 10_000);
            const file = await readFile(path.join(directory, "transcript.txt"));
            assert(file.equals(Buffer.from(text, "utf8")), "Downloaded UTF-8 differs from the preview");
            downloadCount++;
        }
        assert.equal(devTools.posts, 1, "Downloading must not submit another transcription");
        if (invalidSample && invalidSample !== "-") {
            await devTools.selectFile(invalidSample);
            assert(await devTools.evaluate("document.querySelector('#result').hidden && !document.querySelector('#download').hasAttribute('href')"));
            await devTools.click("#start");
            const failed = await pauseUntil(() => devTools.evaluate("JSON.parse(document.querySelector('#upload').dataset.measurement || 'null')"), 25_000);
            assert.equal(failed.error_code, "INVALID_MEDIA");
            assert(await devTools.evaluate("document.querySelector('#result').hidden && !document.querySelector('#download').hasAttribute('href') && !document.querySelector('#start').disabled"));
            staleCleared = true;
        }
    } else {
        failureUiRecovered = await devTools.evaluate(`!document.querySelector('#error').hidden
            && document.querySelector('#result').hidden
            && !document.querySelector('#download').hasAttribute('href')
            && !document.querySelector('#start').disabled`);
        assert(failureUiRecovered, "Page did not recover after the error");
    }
} catch (error) {
    failure = error.code === "ERR_ASSERTION" ? error.message.split("\n")[0] : error.message;
} finally {
    if (devTools) {
        try {
            await devTools.send("Browser.close");
        } catch {
            // Browsers can close the socket before acknowledging their shutdown.
        }
        devTools.socket.close();
    }
    if (!devTools && browser.exitCode === null) browser.kill();
    console.log(JSON.stringify({measurement, downloadCount, staleCleared, failureUiRecovered, oversizeBlocked, posts: devTools?.posts, failure}));
}
