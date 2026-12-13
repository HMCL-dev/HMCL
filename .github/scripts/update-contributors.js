// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL

const fs = require("fs");
const path = require("path");

const README_FILES = [
    "docs/README.md",
    "docs/README_de.md",
    "docs/README_es.md",
    "docs/README_ja.md",
    "docs/README_lzh.md",
    "docs/README_ru.md",
    "docs/README_uk.md",
    "docs/README_zh_Hans.md",
    "docs/README_zh_Hant.md",
];

/// Count unique contributors, merging duplicate anonymous identities.
function countContributors(entries) {
    const logins = new Set();
    const anonymous = [];
    for (const entry of entries) {
        if (entry.login) {
            logins.add(entry.login.toLowerCase());
        } else {
            anonymous.push(entry);
        }
    }

    // Union-find over the anonymous entries so that several email aliases of
    // the same person are counted once.
    const parent = anonymous.map((_, index) => index);
    const find = index => {
        while (parent[index] !== index) {
            parent[index] = parent[parent[index]];
            index = parent[index];
        }
        return index;
    };
    const union = (a, b) => {
        a = find(a);
        b = find(b);
        if (a !== b) {
            parent[b] = a;
        }
    };

    const firstIndexByKey = new Map();
    const addKey = (key, index) => {
        const first = firstIndexByKey.get(key);
        if (first === undefined) {
            firstIndexByKey.set(key, index);
        } else {
            union(first, index);
        }
    };

    anonymous.forEach((entry, index) => {
        const email = (entry.email || "").trim().toLowerCase();
        const name = (entry.name || "").trim().toLowerCase();
        const noreply = /^(\d+)\+/.exec(email);
        if (noreply) {
            addKey(`id:${noreply[1]}`, index);
        }
        if (email.includes("@")) {
            addKey(`email:${email}`, index);
            addKey(`local-name:${email.split("@")[0]}|${name}`, index);
        }
        if (!noreply && !email.includes("@")) {
            addKey(`raw:${email}`, index);
        }
    });

    const anonymousCount = new Set(anonymous.map((_, index) => find(index))).size;
    return logins.size + anonymousCount;
}

/// Round down to the nearest ten so that the README keeps the "more than N" style.
function contributorThreshold(count) {
    return Math.max(10, Math.floor(count / 10) * 10);
}

function formatChineseNumber(number) {
    if (number >= 10000) {
        return String(number);
    }

    const digits = ["零", "一", "二", "三", "四", "五", "六", "七", "八", "九"];
    const units = ["", "十", "百", "千"];
    const values = String(number).split("").map(Number);

    let result = "";
    let pendingZero = false;
    for (let i = 0; i < values.length; i++) {
        const digit = values[i];
        const unit = units[values.length - 1 - i];
        if (digit === 0) {
            pendingZero = result.length > 0;
            continue;
        }
        if (pendingZero) {
            result += "零";
        }
        pendingZero = false;
        result += digits[digit] + unit;
    }

    // Classical style omits the leading 一 in 一百... and 一十...
    if (number >= 100 && number < 200) {
        result = result.replace(/^一百/, "百");
    }
    if (number >= 10 && number < 20) {
        result = result.replace(/^一十/, "十");
    }
    if (number === 1000) {
        result = "千";
    }
    return result;
}

/// Format the threshold as an approximate classical Chinese phrase, e.g. 百五十餘.
function formatClassicalThreshold(threshold) {
    return formatChineseNumber(threshold) + "餘";
}

function replaceContributor(text, value) {
    return text.replace(
        /<!-- contributors -->.*?<!-- \/contributors -->/g,
        `<!-- contributors -->${value}<!-- /contributors -->`
    );
}

module.exports = async ({ github, context, core }) => {
    const owner = context.repo.owner;
    const repo = context.repo.repo;

    const entries = await github.paginate(github.rest.repos.listContributors, {
        owner,
        repo,
        per_page: 100,
        anon: 1,
    });

    const count = countContributors(entries);
    const threshold = contributorThreshold(count);
    const root = process.env.GITHUB_WORKSPACE || process.cwd();

    let changedFiles = 0;
    for (const file of README_FILES) {
        const filePath = path.join(root, file);
        const text = fs.readFileSync(filePath, "utf8");
        const value = file.endsWith("README_lzh.md")
            ? formatClassicalThreshold(threshold)
            : String(threshold);
        const updated = replaceContributor(text, value);
        if (updated !== text) {
            fs.writeFileSync(filePath, updated);
            changedFiles++;
        }
    }

    core.info(`Contributors: raw=${entries.length}, deduplicated=${count}, threshold=${threshold}, updated=${changedFiles}`);
    core.setOutput("changed", changedFiles > 0 ? "true" : "false");
    core.setOutput("threshold", threshold);
    core.setOutput("raw", entries.length);
    core.setOutput("dedup", count);
};

module.exports.countContributors = countContributors;
module.exports.contributorThreshold = contributorThreshold;
module.exports.formatClassicalThreshold = formatClassicalThreshold;
module.exports.replaceContributor = replaceContributor;
