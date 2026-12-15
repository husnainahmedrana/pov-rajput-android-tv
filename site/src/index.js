// Nabrio's website, at nabrio.app. The older names (nabrio.rajput.cc, pov.rajput.cc from before the rename, and
// www.nabrio.app) send every request, path included, to the same page on nabrio.app, so short links such as /tv and
// /discord keep working. The account and phone-link server answers on nabrio.app too: /v1/… (the app's API), /link
// and /go (type the TV's code) and /l/… (the page the TV's QR code opens) go to the pov-backup Worker.
const HOME = "nabrio.app";
const OLD = new Set(["nabrio.rajput.cc", "pov.rajput.cc", "www.nabrio.app"]);
const BACKUP_PATH = /^\/(v1\/|l\/|link$|go$)/;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (OLD.has(url.hostname)) {
      url.hostname = HOME;
      return Response.redirect(url.toString(), 301);
    }
    if (BACKUP_PATH.test(url.pathname)) return env.BACKUP.fetch(request);
    return env.ASSETS.fetch(request);
  },
};
