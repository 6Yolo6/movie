// Serve a production Next build inside the browser's request interceptor.
const fs = require('node:fs');
const path = require('node:path');

const mime = { '.js': 'application/javascript', '.css': 'text/css', '.html': 'text/html', '.rsc': 'text/x-component', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon' };
function safeFile(root, relative) {
    const file = path.resolve(root, relative);
    if (!file.startsWith(root + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) return null;
    return fs.realpathSync(file).startsWith(root + path.sep) ? file : null;
}

module.exports = function serveBuild(route, build, url) {
    // The build has complete page responses, not streaming router prefetch responses.
    if (route.request().headers()['next-router-prefetch']) return route.abort();
    let file;
    const pathname = decodeURIComponent(url.pathname);
    if (pathname.startsWith('/_next/static/')) file = safeFile(path.join(build, 'static'), pathname.slice('/_next/static/'.length));
    else {
        file = safeFile(path.resolve(build, '../public'), pathname.slice(1));
        if (!file) file = safeFile(path.join(build, 'server/app'), (pathname === '/' ? 'index' : pathname.slice(1).replace(/\/$/, '')) + (route.request().headers().rsc === '1' ? '.rsc' : '.html'));
    }
    if (!file) return route.fulfill({ status: 404, body: 'No generated fixture route' });
    return route.fulfill({ status: 200, contentType: mime[path.extname(file)] || 'application/octet-stream', body: fs.readFileSync(file) });
};
