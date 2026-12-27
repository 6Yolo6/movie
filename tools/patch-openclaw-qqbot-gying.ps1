param(
    [string]$OpenClawHome = "$env:USERPROFILE\.openclaw",
    [string]$SearchUrl = "http://host.docker.internal:8880/api/qq-bot/search-reply",
    [string]$OpenClawContainer = "openclaw-openclaw-gateway-1",
    [switch]$SkipGatewayRestart
)

$ErrorActionPreference = "Stop"

$pluginRoot = Join-Path $OpenClawHome "npm\projects"

$pluginFile = Get-ChildItem -Path $pluginRoot -Recurse -File -Filter "slash-commands.js" |
    Where-Object { $_.FullName -like "*@tencent-connect*openclaw-qqbot*dist*src*slash-commands.js" } |
    Select-Object -First 1

if (-not $pluginFile) {
    throw "OpenClaw QQBot slash-commands.js not found under $OpenClawHome"
}

$gatewayFile = Get-ChildItem -Path $pluginRoot -Recurse -File -Filter "gateway.js" |
    Where-Object { $_.FullName -like "*@tencent-connect*openclaw-qqbot*dist*src*gateway.js" } |
    Select-Object -First 1

if (-not $gatewayFile) {
    throw "OpenClaw QQBot gateway.js not found under $OpenClawHome"
}

$projectDir = Get-ChildItem -Path $pluginRoot -Directory |
    Where-Object { $pluginFile.FullName.StartsWith($_.FullName, [System.StringComparison]::OrdinalIgnoreCase) } |
    Select-Object -First 1
if (-not $projectDir) {
    throw "OpenClaw QQBot npm project root could not be resolved"
}
$qrPackage = Join-Path $projectDir.FullName "node_modules\qrcode\package.json"
if (-not (Test-Path $qrPackage)) {
    Push-Location $projectDir.FullName
    try {
        & npm.cmd install qrcode@1.5.4 --save-exact --ignore-scripts
        if ($LASTEXITCODE -ne 0) {
            throw "npm install qrcode failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }
}

$path = $pluginFile.FullName
$content = Get-Content -Raw -Encoding UTF8 $path

$desiredHelper = @'
function buildGyingDefaultReply() {
    return "@机器人 片名（也可搜/找 片名）。\n查资料请发 考公 行测、考研 数学、电子书 红楼梦、资料 Python。\n资料自动转存后返回临时分享，请在到期前保存。";
}
async function buildGyingQrMediaUrls(reply) {
    const matches = String(reply ?? "").match(/https:\/\/pan\.quark\.cn\/s\/[^\s]+/giu) ?? [];
    const urls = [...new Set(matches)].slice(0, 5);
    if (urls.length === 0) {
        return [];
    }
    try {
        const imported = await import("qrcode");
        const qrcode = imported.default ?? imported;
        return await Promise.all(urls.map((url) => qrcode.toDataURL(url, {
            errorCorrectionLevel: "M",
            margin: 2,
            width: 420,
        })));
    } catch (err) {
        console.warn(`[gying-qqbot] QR generation failed: ${err instanceof Error ? err.message : String(err)}`);
        return [];
    }
}
async function runGyingMovieSearch(ctx, keyword) {
    const safeKeyword = String(keyword ?? "").trim();
    if (!safeKeyword) {
        return buildGyingDefaultReply();
    }
    const searchUrl = ctx.accountConfig?.gyingSearchUrl ?? process.env.GYING_QQBOT_SEARCH_URL;
    const searchToken = ctx.accountConfig?.gyingSearchToken ?? process.env.GYING_QQBOT_SEARCH_TOKEN;
    if (!searchUrl) {
        return "\u8d44\u6e90\u641c\u7d22\u63a5\u53e3\u672a\u914d\u7f6e\u3002";
    }
    const url = new URL(searchUrl);
    url.searchParams.set("keyword", ctx.gyingContinuation ? "续选：" + safeKeyword : safeKeyword);
    if (ctx.senderId) {
        url.searchParams.set("userKey", String(ctx.senderId));
    }
    const headers = {};
    if (searchToken) {
        headers.Authorization = `Bearer ${searchToken}`;
    }
    try {
        const response = await fetch(url, { headers });
        const raw = await response.text();
        let body = {};
        try {
            body = raw ? JSON.parse(raw) : {};
        } catch {
            body = {};
        }
        if (!response.ok) {
            return `\u8d44\u6e90\u641c\u7d22\u5931\u8d25\uff1aHTTP ${response.status}`;
        }
        if (body.silent === true) return { gyingSilent: true };
        const reply = body.reply || "\u6682\u65f6\u6ca1\u6709\u53ef\u7528\u56de\u590d\u3002";
        const mediaUrls = await buildGyingQrMediaUrls(reply);
        return mediaUrls.length > 0 ? { text: reply, mediaUrls } : reply;
    } catch (err) {
        return `\u8d44\u6e90\u641c\u7d22\u5931\u8d25\uff1a${err instanceof Error ? err.message : String(err)}`;
    }
}
function extractGyingTextCommand(content) {
    const normalized = String(content ?? "").replace(/\u3000/g, " ").trim();
    if (/^(?:[1-9]|10)$/.test(normalized)) {
        return normalized;
    }
    const resourcePreferencePattern = /^(?:(?:\u7f51\u76d8|\u4e91\u76d8)?\s*(?:\u5938\u514b|\u767e\u5ea6(?:\u7f51\u76d8|\u4e91\u76d8|\u4e91)?|\u963f\u91cc(?:\u4e91\u76d8|\u7f51\u76d8|\u4e91)?|uc(?:\u7f51\u76d8|\u4e91\u76d8)?|\u8fc5\u96f7(?:\u7f51\u76d8)?|115(?:\u7f51\u76d8|\u4e91\u76d8)?|123(?:\u7f51\u76d8|\u4e91\u76d8)?|pikpak|\u5929\u7ffc(?:\u7f51\u76d8|\u4e91\u76d8)?|(?:\u4e2d\u56fd)?\u79fb\u52a8(?:\u7f51\u76d8|\u4e91\u76d8)?|\u5168\u90e8|\u6240\u6709|\u4efb\u610f|\u7efc\u5408)(?:\s*\d{1,2}\s*(?:\u6761|\u4e2a)?)?|(?:\u8d44\u6e90|\u66f4\u591a)(?:\s*\d{1,2}\s*(?:\u6761|\u4e2a)?)?)$/iu;
    if (/^(?:上一页|上页|下一页|下页|more|next|prev|previous)$/iu.test(normalized)
            || /^#?(?:资料|电子书|考公|考研)(?:[\s:：]+.*)?$/u.test(normalized)
            || resourcePreferencePattern.test(normalized)) {
        return normalized;
    }
    if (/^(?:帮助|菜单|怎么用|如何使用|help)$/iu.test(normalized)) return "";
    if (/^(?:帮|请|能|可以|有没有|有无|想|我想|麻烦|找一下|搜索一下|搜索.*(?:资源|吗)|搜.*(?:资源|吗))/u.test(normalized)) {
        return normalized.length <= 80 ? "自然语言：" + normalized : null;
    }
    for (const prefix of ["搜索", "搜", "找"]) {
        if (normalized === prefix) {
            return "";
        }
        if (normalized.startsWith(prefix)) {
            return normalized.slice(prefix.length).trim();
        }
    }
    if (!normalized || normalized.length > 80) return null;
    return "自然语言：" + normalized;
}
'@
$helperPattern = '(?s)(?:function buildGyingDefaultReply\(\)|(?:async\s+)?function runGyingMovieSearch\(ctx, keyword\)).*?(?=// ============ 内置指令 ============)'
if ($content -match $helperPattern) {
    $content = [regex]::Replace($content, $helperPattern, { $desiredHelper + [Environment]::NewLine })
} elseif ($content -notmatch 'function runGyingMovieSearch') {
    $anchor = '// ============ 内置指令 ============'
    if (!$content.Contains($anchor)) { throw 'Cannot locate QQBot command registry' }
    $content = $content.Replace($anchor, $desiredHelper + [Environment]::NewLine + $anchor)
} else {
    throw 'Unknown QQBot helper layout'
}

if ($content -notmatch 'name: "movie"') {
    $movieCommand = @'
registerCommand({
    name: "movie",
    description: "\u641c\u7d22\u5f71\u89c6\u8d44\u6e90",
    usage: [
        `/movie \u4eba\u751f\u5207\u5272\u672f`,
        `/search \u4eba\u751f\u5207\u5272\u672f`,
        `\u641c \u4eba\u751f\u5207\u5272\u672f`,
        ``,
        `\u641c\u7d22\u7ad9\u5185\u5f71\u89c6\u4fe1\u606f\u548c\u8d44\u6e90\u94fe\u63a5\u3002`,
    ].join("\n"),
    handler: (ctx) => runGyingMovieSearch(ctx, ctx.args),
});
registerCommand({
    name: "search",
    description: "\u641c\u7d22\u5f71\u89c6\u8d44\u6e90",
    usage: `/search \u4eba\u751f\u5207\u5272\u672f`,
    handler: (ctx) => runGyingMovieSearch(ctx, ctx.args),
});
'@
    $content = $content -replace "(\r?\n/\*\*\r?\n \* /bot-version)", "`n$movieCommand`$1"
}

if ($content -match 'if \(!content\.startsWith\("/"\)\)\r?\n        return null;') {
    $content = $content -replace 'if \(!content\.startsWith\("/"\)\)\r?\n        return null;', "if (!content.startsWith(`"/`")) {`n        const keyword = extractGyingTextCommand(content);`n        if (keyword !== null) {`n            return runGyingMovieSearch(ctx, keyword);`n        }`n        return ctx.gyingMentionFallback ? buildGyingDefaultReply() : null;`n    }"
}
$content = $content -replace 'return null;\r?\n    \}\r?\n    // 解析指令名和参数',
        "return ctx.gyingMentionFallback ? buildGyingDefaultReply() : null;`n    }`n    // 解析指令名和参数"
$content = $content -replace 'if \(!cmd\)\r?\n        return null; // 不是插件级指令，交给框架',
        "if (!cmd)`n        return ctx.gyingMentionFallback ? buildGyingDefaultReply() : null; // 不是插件级指令，交给框架"

$content = $content.Replace('return ctx.gyingMentionFallback ? buildGyingDefaultReply() : null;',
        'return ctx.gyingMentionFallback ? { gyingSilent: true } : null;')
$gatewayPath = $gatewayFile.FullName
$gatewayContent = Get-Content -Raw -Encoding UTF8 $gatewayPath
$progressTextBlock = @'
const progressText = msg.type === "group" && msg.senderId
                        ? `<@${msg.senderId}> \u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...`
                        : "\u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...";
'@
$gatewayContent = [regex]::Replace(
        $gatewayContent,
        '(?s)const progressText\s*=.*?;',
        $progressTextBlock)
if ($gatewayContent -notmatch 'sendC2CImageMessage') {
    $gatewayContent = $gatewayContent -replace 'sendC2CMessage, sendChannelMessage, sendGroupMessage,',
            'sendC2CMessage, sendChannelMessage, sendGroupMessage, sendC2CImageMessage, sendGroupImageMessage,'
}
$gatewayContent = $gatewayContent -replace '(?m)^[ \t]*const isGyingMovieSearchCommand = \(text\) => .*?;\r?\n', ""
$gatewayContent = $gatewayContent -replace '(?m)^[ \t]*const isGyingSearchStartCommand = \(text\) => .*?;\r?\n', ''
$gatewayContent = $gatewayContent -replace '(?m)^[ \t]*const isGyingMentionFallback = \(msg\) => .*?;\r?\n', ''
$authorizationBlock = @'
    const getAdminAllowFrom = () => {
        const accountAllowFrom = Array.isArray(account.config?.allowFrom) ? account.config.allowFrom : [];
        const ownerAllowFrom = Array.isArray(cfg?.commands?.ownerAllowFrom) ? cfg.commands.ownerAllowFrom : [];
        const commandAllowFrom = Array.isArray(cfg?.commands?.allowFrom?.qqbot) ? cfg.commands.allowFrom.qqbot : [];
        return [...accountAllowFrom, ...ownerAllowFrom, ...commandAllowFrom]
            .map((entry) => String(entry).trim().replace(/^qqbot:/i, "").toUpperCase())
            .filter(Boolean);
    };
    const isAdminCommandAuthorized = (msg) => {
        const senderId = String(msg?.senderId ?? "").trim().toUpperCase();
        return Boolean(senderId) && getAdminAllowFrom().includes(senderId);
    };
    const isAdminSlashCommand = (content) => {
        const command = String(content ?? "").trim().split(/\s+/, 1)[0].toLowerCase();
        return command === "/stop" || command === "/approve" || command.startsWith("/bot-");
    };
    const sendUnauthorizedCommandReply = async (msg) => {
        const token = await getAccessToken(account.appId, account.clientSecret);
        const text = "\u65e0\u6743\u6267\u884c\u7ba1\u7406\u547d\u4ee4\u3002";
        if (msg.type === "group" && msg.groupOpenid) {
            await sendGroupMessage(token, msg.groupOpenid, msg.senderId ? `<@${msg.senderId}> ${text}` : text, msg.messageId);
        }
        else if (msg.type === "c2c" || msg.type === "dm") {
            await sendC2CMessage(token, msg.senderId, text, msg.messageId);
        }
    };
'@
if ($gatewayContent -notmatch 'const isAdminCommandAuthorized') {
    $gatewayContent = $gatewayContent -replace 'const URGENT_COMMANDS = \["/stop", "/approve"\];', ('const URGENT_COMMANDS = ["/stop", "/approve"];' + [Environment]::NewLine + [Environment]::NewLine + $authorizationBlock.TrimStart().TrimEnd())
}
$gyingMovieSearchCommandLine = '    const isGyingMovieSearchCommand = (text) => /^(?:(?:\u641c|\u627e)(?:\s+.+)?|(?:[1-9]|10)|上一页|上页|下一页|下页|more|next|prev|previous|#?(?:考公|考研|电子书|资料)(?:[\s:：]+.*)?|(?:(?:\u7f51\u76d8|\u4e91\u76d8)?\s*(?:\u5938\u514b|\u767e\u5ea6(?:\u7f51\u76d8|\u4e91\u76d8|\u4e91)?|\u963f\u91cc(?:\u4e91\u76d8|\u7f51\u76d8|\u4e91)?|uc(?:\u7f51\u76d8|\u4e91\u76d8)?|\u8fc5\u96f7(?:\u7f51\u76d8)?|115(?:\u7f51\u76d8|\u4e91\u76d8)?|123(?:\u7f51\u76d8|\u4e91\u76d8)?|pikpak|\u5929\u7ffc(?:\u7f51\u76d8|\u4e91\u76d8)?|(?:\u4e2d\u56fd)?\u79fb\u52a8(?:\u7f51\u76d8|\u4e91\u76d8)?|\u5168\u90e8|\u6240\u6709|\u4efb\u610f|\u7efc\u5408)(?:\s*\d{1,2}\s*(?:\u6761|\u4e2a)?)?|(?:\u8d44\u6e90|\u66f4\u591a)(?:\s*\d{1,2}\s*(?:\u6761|\u4e2a)?)?))$/iu.test(String(text ?? "").trim());'
$gyingSearchStartCommandLine = '    const isGyingSearchStartCommand = (text) => /^(?:(?:\/movie|\/search)\s+.+|(?:搜|找)\s*.*|#?(?:考公|考研|电子书|资料)(?:[\s:：]+.*)?)$/iu.test(String(text ?? "").trim());'
$mentionLine = '    const isGyingMentionFallback = (msg) => msg?.type === "group" && (msg?.eventType === "GROUP_AT_MESSAGE_CREATE" || msg?.mentions?.some((mention) => mention?.is_you));'
$urgentLine = 'const URGENT_COMMANDS = ["/stop", "/approve"];'
$gatewayContent = $gatewayContent.Replace($urgentLine, ($urgentLine, $gyingMovieSearchCommandLine, $gyingSearchStartCommandLine, $mentionLine -join "`n"))

if ($gatewayContent -match 'if \(!content\.startsWith\("/"\)\) \{\r?\n            msgQueue\.enqueue\(msg\);\r?\n            return;\r?\n        \}') {
    $gatewayContent = $gatewayContent -replace 'if \(!content\.startsWith\("/"\)\) \{\r?\n            msgQueue\.enqueue\(msg\);\r?\n            return;\r?\n        \}', "if (!content.startsWith(`"/`") && !isGyingMovieSearchCommand(content) && !isGyingMentionFallback(msg)) {`n            msgQueue.enqueue(msg);`n            return;`n        }"
}
$gatewayContent = $gatewayContent -replace 'if \(!content\.startsWith\("/"\) && !isGyingMovieSearchCommand\(content\)\) \{',
        'if (!content.startsWith("/") && !isGyingMovieSearchCommand(content) && !isGyingMentionFallback(msg)) {'
if ($gatewayContent -notmatch 'isAdminSlashCommand\(content\) && !isAdminCommandAuthorized\(msg\)') {
    $authorizationGuard = @'
        if (isAdminSlashCommand(content) && !isAdminCommandAuthorized(msg)) {
            log?.warn?.(`[qqbot:${account.accountId}] Blocked unauthorized admin command: sender=${String(msg.senderId ?? "").slice(0, 80)}, command=${content.slice(0, 40)}`);
            try {
                await sendUnauthorizedCommandReply(msg);
            }
            catch (err) {
                log?.warn?.(`[qqbot:${account.accountId}] Failed to send unauthorized-command reply: ${err}`);
            }
            return;
        }
'@
    $gatewayContent = $gatewayContent -replace '(if \(!content\.startsWith\("/"\) && !isGyingMovieSearchCommand\(content\) && !isGyingMentionFallback\(msg\)\) \{\r?\n            msgQueue\.enqueue\(msg\);\r?\n            return;\r?\n        \})', ('$1' + "`n" + $authorizationGuard.TrimEnd())
}
$groupGate = '        if (msg.type === "group" && !isGyingMentionFallback(msg) && !isAdminSlashCommand(content) && (!isGyingMovieSearchCommand(content) || isGyingSearchStartCommand(content))) return;'
$gatewayContent = [regex]::Replace($gatewayContent,
        '(?m)^[ \t]*if \(msg\.type === "group" && (?:\(isGyingSearchStartCommand\(content\)|!isGyingMentionFallback\(msg\)).*?return;\r?\n', '')
$gatewayContent = $gatewayContent -replace 'const content = \(msg\.content \?\? ""\)\.trim\(\);',
        ('const content = (msg.content ?? "").trim();' + [Environment]::NewLine + $groupGate)
$gatewayContent = $gatewayContent -replace '\r?\n[ \t]*gying(?:MentionFallback|Continuation): .*?,\r?(?=\n)', ''
$gatewayContent = $gatewayContent -replace 'queueSnapshot: msgQueue\.getSnapshot\(peerId\),',
        'queueSnapshot: msgQueue.getSnapshot(peerId),
            gyingMentionFallback: isGyingMentionFallback(msg),
            gyingContinuation: msg.type === "group" && !isGyingMentionFallback(msg),'
if ($gatewayContent -notmatch 'Gying search progress sent') {
    $progressHandler = @'
            let gyingProgressToken = null;
            if (isGyingSearchStartCommand(content)) {
                try {
                    gyingProgressToken = await getAccessToken(account.appId, account.clientSecret);
                    const progressText = msg.type === "group" && msg.senderId
                        ? `<@${msg.senderId}> \u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...`
                        : "\u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...";
                    if (msg.type === "group" && msg.groupOpenid) {
                        await sendGroupMessage(gyingProgressToken, msg.groupOpenid, progressText, msg.messageId);
                    }
                    else if (msg.type === "c2c" || msg.type === "dm") {
                        await sendC2CMessage(gyingProgressToken, msg.senderId, progressText, msg.messageId);
                    }
                    log?.info(`[qqbot:${account.accountId}] Gying search progress sent`);
                }
                catch (progressErr) {
                    log?.warn?.(`[qqbot:${account.accountId}] Failed to send Gying search progress: ${progressErr}`);
                }
            }
'@
    $gatewayContent = $gatewayContent -replace '(?m)^\s*const reply = await matchSlashCommand\(cmdCtx\);$',
            ($progressHandler + "`n            const reply = await matchSlashCommand(cmdCtx);")
}
$gatewayContent = [regex]::Replace(
        $gatewayContent,
        '(?s)const progressText = msg\.type === "group" && msg\.senderId\s*\? `<@\$\{msg\.senderId\}>.*?\s*: ".*?";',
        'const progressText = msg.type === "group" && msg.senderId
                        ? `<@${msg.senderId}> \u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...`
                        : "\u6b63\u5728\u641c\u7d22\u8d44\u6e90\uff0c\u8bf7\u7a0d\u540e...";')
$gatewayContent = $gatewayContent -replace 'const token = await getAccessToken\(account\.appId, account\.clientSecret\);',
        'const token = gyingProgressToken ?? await getAccessToken(account.appId, account.clientSecret);'
$gatewayContent = [regex]::Replace(
        $gatewayContent,
        'const token = gyingProgressToken \?\? await getAccessToken\(account\.appId, account\.clientSecret\);',
        'const token = await getAccessToken(account.appId, account.clientSecret);',
        1)
$gatewayContent = [regex]::Replace(
        $gatewayContent,
        '(let gyingProgressToken = null;[\s\S]*?const token = )await getAccessToken\(account\.appId, account\.clientSecret\);',
        '$1gyingProgressToken ?? await getAccessToken(account.appId, account.clientSecret);',
        1)
$gatewayContent = $gatewayContent -replace 'const isFileResult = typeof reply === "object" && reply !== null && "filePath" in reply;\r?\n\s*const replyText = isFileResult \? reply\.text : reply;\r?\n\s*const replyFile = isFileResult \? reply\.filePath : null;',
        "const isStructuredResult = typeof reply === `"object`" && reply !== null;`n            const rawReplyText = isStructuredResult ? reply.text : reply;`n            const replyText = msg.type === `"group`" && msg.senderId ? ``<@`${msg.senderId}> `${rawReplyText}`` : rawReplyText;`n            const replyFile = isStructuredResult && `"filePath`" in reply ? reply.filePath : null;`n            const replyMediaUrls = isStructuredResult ? (reply.mediaUrls ?? (reply.mediaUrl ? [reply.mediaUrl] : [])) : [];"
if ($gatewayContent -notmatch 'Gying QR image sent') {
    $mediaHandler = @'
            for (const mediaUrl of replyMediaUrls) {
                try {
                    if (msg.type === "group" && msg.groupOpenid) {
                        await sendGroupImageMessage(token, msg.groupOpenid, mediaUrl, msg.messageId);
                    }
                    else if (msg.type === "c2c" || msg.type === "dm") {
                        await sendC2CImageMessage(token, msg.senderId, mediaUrl, msg.messageId);
                    }
                    log?.info(`[qqbot:${account.accountId}] Gying QR image sent`);
                }
                catch (mediaErr) {
                    log?.error(`[qqbot:${account.accountId}] Failed to send Gying QR image: ${mediaErr}`);
                }
            }
'@
    $directReplyPattern = '(?s)(\s*if \(replyFile\) \{.*?\r?\n\s*\})(\r?\n\s*\}\r?\n\s*catch \(err\) \{)'
    $gatewayContent = [regex]::Replace(
            $gatewayContent,
            $directReplyPattern,
            '$1' + "`n" + $mediaHandler + '$2',
            1)
}
$matched = 'const reply = await matchSlashCommand(cmdCtx);'
$silentGate = '            if (reply?.gyingSilent || (reply === null && msg.type === "group" && !content.startsWith("/"))) return;'
if (!$gatewayContent.Contains($silentGate)) {
    $gatewayContent = $gatewayContent.Replace($matched, $matched + [Environment]::NewLine + $silentGate)
}
foreach ($line in @($groupGate, $silentGate, $gyingMovieSearchCommandLine, $gyingSearchStartCommandLine, $mentionLine,
        'gyingContinuation: msg.type === "group"', 'isAdminSlashCommand(content) && !isAdminCommandAuthorized(msg)')) {
    if ([regex]::Matches($gatewayContent, [regex]::Escape($line)).Count -ne 1) {
        throw 'Unexpected QQBot routing layout'
    }
}

# A matched plugin command must stay handled even if its QQ reply cannot be sent.
# Only the explicit unmatched/delegate branches may enqueue a message for the agent.
$slashCommandErrorFallback = @'
        catch (err) {
            log?.error(`[qqbot:${account.accountId}] Slash command error: ${err}`);
            // 出错时回退到正常入队
            msgQueue.enqueue(msg);
        }
'@
$slashCommandErrorTerminal = @'
        catch (err) {
            log?.error(`[qqbot:${account.accountId}] Slash command error: ${err}`);
            // Plugin command errors must never enter the agent queue.
            return;
        }
'@
# Normalize only line endings so this narrow replacement is identical on Windows/Linux.
$gatewayContent = $gatewayContent.Replace("`r`n", "`n")
$slashCommandErrorFallback = $slashCommandErrorFallback.Replace("`r`n", "`n")
$slashCommandErrorTerminal = $slashCommandErrorTerminal.Replace("`r`n", "`n")
$fallbackCount = [regex]::Matches($gatewayContent, [regex]::Escape($slashCommandErrorFallback)).Count
$terminalCount = [regex]::Matches($gatewayContent, [regex]::Escape($slashCommandErrorTerminal)).Count
if (($fallbackCount -eq 1) -and ($terminalCount -eq 0)) {
    $gatewayContent = $gatewayContent.Replace($slashCommandErrorFallback, $slashCommandErrorTerminal)
} elseif (($fallbackCount -ne 0) -or ($terminalCount -ne 1)) {
    throw "Unexpected QQBot command error handler; stop before installing the gateway"
}
if ($gatewayContent.Contains($slashCommandErrorFallback) -or
        ([regex]::Matches($gatewayContent, [regex]::Escape($slashCommandErrorTerminal)).Count -ne 1)) {
    throw "QQBot command error handler verification failed"
}

[System.IO.File]::WriteAllText($path, $content, [System.Text.UTF8Encoding]::new($false))
[System.IO.File]::WriteAllText($gatewayPath, $gatewayContent, [System.Text.UTF8Encoding]::new($false))

$runtimePluginPath = $null
$containerRunning = $false
if ($OpenClawContainer -and (Get-Command docker -ErrorAction SilentlyContinue)) {
    $containerRunning = (docker inspect --format '{{.State.Running}}' $OpenClawContainer 2>$null) -eq "true"
}
if ($containerRunning) {
    # Keep one canonical secured runtime path. OpenClaw may have stale copies from
    # previous installs; loading more than one QQBot package makes patch behavior
    # nondeterministic because the first loaded plugin wins message interception.
    $runtimeProject = "/home/node/.openclaw-runtime-plugins/qqbot-project"
    $runtimePluginPath = "$runtimeProject/node_modules/@tencent-connect/openclaw-qqbot"
    docker exec -u 0 $OpenClawContainer mkdir -p $runtimeProject | Out-Null
    docker cp $gatewayPath "${OpenClawContainer}:$runtimePluginPath/dist/src/gateway.js" | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to copy the patched QQBot gateway to its runtime path"
    }
    docker cp $path "${OpenClawContainer}:$runtimePluginPath/dist/src/slash-commands.js" | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to copy the patched QQBot command handler to its runtime path"
    }
    docker exec -u 0 $OpenClawContainer chown -R node:node /home/node/.openclaw-runtime-plugins | Out-Null
    docker exec -u 0 $OpenClawContainer chmod -R go-w /home/node/.openclaw-runtime-plugins | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to synchronize the secured OpenClaw QQBot runtime copy"
    }
}

$configPath = Join-Path $OpenClawHome "openclaw.json"
if (Test-Path $configPath) {
    $config = Get-Content -Raw -Encoding UTF8 $configPath | ConvertFrom-Json
    if (-not $config.channels) {
        $config | Add-Member -NotePropertyName channels -NotePropertyValue ([pscustomobject]@{})
    }
    if (-not $config.channels.qqbot) {
        $config.channels | Add-Member -NotePropertyName qqbot -NotePropertyValue ([pscustomobject]@{})
    }
    $config.channels.qqbot | Add-Member -NotePropertyName gyingSearchUrl -NotePropertyValue $SearchUrl -Force
    if ($runtimePluginPath) {
        if (-not $config.plugins) {
            $config | Add-Member -NotePropertyName plugins -NotePropertyValue ([pscustomobject]@{})
        }
        if (-not $config.plugins.load) {
            $config.plugins | Add-Member -NotePropertyName load -NotePropertyValue ([pscustomobject]@{})
        }
        $paths = @($config.plugins.load.paths) | Where-Object {
            $_ -notlike '/home/node/.openclaw-runtime-plugins/*/node_modules/@tencent-connect/openclaw-qqbot'
        }
        $paths = @(@($paths + $runtimePluginPath) | Select-Object -Unique)
        $config.plugins.load | Add-Member -NotePropertyName paths -NotePropertyValue $paths -Force
    }
    $config | ConvertTo-Json -Depth 12 | Set-Content -Encoding UTF8 $configPath
}

if ($containerRunning -and -not $SkipGatewayRestart) {
    docker restart $OpenClawContainer | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to restart $OpenClawContainer"
    }
}

Write-Output "Patched $path"
Write-Output "Patched $gatewayPath"
if ($runtimePluginPath) {
    Write-Output "Synchronized secured runtime plugin: $runtimePluginPath"
}
