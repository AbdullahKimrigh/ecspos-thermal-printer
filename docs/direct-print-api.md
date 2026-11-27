# Direct Print API

Thermal Printer (v1.3.0+) runs a small HTTP server **on the phone**. Odoo, or any ERP or web app open in the phone's browser, can POST a PDF to it, and the app prints the PDF immediately on the configured printer. Nothing is downloaded or saved to the phone's Downloads folder.

```
Odoo in Chrome (same phone) ──POST PDF──▶ http://127.0.0.1:8089/print ──▶ Thermal Printer app ──▶ printer
                                                                            (ESC/POS, CPCL, ZPL,
                                                                             TSPL, EPL2, Star)
```

The ERP only sends a PDF. Converting it to the printer's language and resolution is done by the app.

## Setup in the app

1. Configure a printer and switch on **Default printer**.
2. Under **Direct Print API**, switch on **Enable Direct Print API**.
3. Copy the **Print URL** and the **Token** into the ERP's settings.
4. Tap **Disable battery optimization** so Android does not stop the background service.
5. Optionally, in **Allowed sites**, list the ERP origin (for example `https://mycompany.odoo.com`). Other websites are then refused even if they know the token.

The server listens on `127.0.0.1` by default, so only this phone can reach it. **Allow other devices on Wi-Fi** makes it listen on the LAN too. With that switched on, anyone on the network who has the token can print.

## Endpoints

Base URL: `http://127.0.0.1:8089` (the port can be changed in the app).

All endpoints except `/status` need the token, sent in one of these ways:
- the `X-Print-Token: <token>` header (recommended);
- `Authorization: Bearer <token>`;
- `?token=<token>`.

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/status` | Is the app running? No token needed. Returns `{"app","version","apiVersion":1,"ready","accepts"}`. `ready` is `true` when a default printer is set. |
| `GET` | `/printers` | List the configured printers: `[{"id","name","driver","connection","paperWidthMm","enabled","isDefault"}]`. |
| `POST` | `/print` | Print a PDF. Returns `202 {"jobId","state","printerId"}`. |
| `GET` | `/jobs/{id}` | Job status: `{"id","state","printerId","copies","retryCount","error","createdAt","updatedAt"}`. |
| `DELETE` | `/jobs/{id}` | Cancel a job that hasn't started printing. Returns `409` if it is already printing or finished. |

### `POST /print`

The body is the PDF, sent in one of three forms:

1. **Raw body** (recommended): `Content-Type: application/pdf`, with the PDF bytes as the body.
2. **Form upload**: `multipart/form-data`, with the PDF in a part named `file`. Options can be sent as extra form fields.
3. **JSON**: `Content-Type: application/json`, with body `{"pdf": "<base64>", ...options}`. A `data:application/pdf;base64,` prefix is accepted.

Options go in the query string (or as form or JSON fields):

| Option | Default | Meaning |
|---|---|---|
| `printerId` | the app's default printer | An `id` from `/printers`. |
| `copies` | `1` | 1–20. |
| `paperWidth` | the printer's setting | `58` or `80` (mm), to override the paper width for this job. |
| `preview` | `false` | `true` shows the app's preview screen instead of printing straight away. |

Limits: the PDF can be up to 20 MB. A body that isn't a PDF is refused with `415`.

### Job states

`PENDING` → `RENDERING` → `PRINTING` → `COMPLETED`

A job that hits an error goes to `RETRYING` (it retries up to 3 times) and then `FAILED`, with `error` set. A cancelled job is `CANCELLED`. `PENDING_PREVIEW` means the job is waiting for the user to confirm it in the app's preview screen.

### Errors

Every error returns a JSON body `{"error": "message"}`.

| Status | When |
|---|---|
| `400` | Bad option, unknown or disabled `printerId`, or a malformed body. |
| `401` | The token is missing or wrong. |
| `403` | The page's `Origin` isn't in the app's **Allowed sites** list. |
| `404` | Unknown endpoint or job. |
| `409` | The job can't be cancelled because it's already printing or finished. |
| `413` | The body is larger than the limit. |
| `415` | The body isn't a PDF. |
| `503` | No default printer is set and the request didn't give a `printerId`. |

If the request fails to connect at all, the app isn't running or the API is switched off. In that case the ERP should fall back to its normal download.

## Browser notes

- **Mixed content.** An HTTPS page may call `http://127.0.0.1`: browsers treat loopback addresses as secure. Use `127.0.0.1` (or `localhost`), not the phone's LAN IP.
- **CORS.** The app answers `OPTIONS` preflight requests and echoes the page's `Origin`. It accepts the `Content-Type`, `X-Print-Token` and `Authorization` request headers.
- **Chrome Private / Local Network Access.** The app answers `Access-Control-Request-Private-Network` with `Access-Control-Allow-Private-Network: true`. Newer Chrome versions ask the user once to allow the site to "access other apps and services on this device". Choose **Allow**.
- **Use Chrome.** The Odoo Android app's built-in WebView may block requests to local addresses. Open Odoo in Chrome on the phone if direct printing doesn't work in the Odoo app.

## Example: plain JavaScript

```js
async function directPrint(pdfBlob, { url = "http://127.0.0.1:8089/print", token, printerId, copies = 1 } = {}) {
  const params = new URLSearchParams({ copies: String(copies) });
  if (printerId) params.set("printerId", printerId);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 15000);
  try {
    const response = await fetch(`${url}?${params}`, {
      method: "POST",
      headers: { "Content-Type": "application/pdf", "X-Print-Token": token },
      body: pdfBlob,
      signal: controller.signal,
    });
    if (!response.ok) throw new Error((await response.json()).error || `HTTP ${response.status}`);
    return await response.json(); // { jobId, state, printerId }
  } finally {
    clearTimeout(timer);
  }
}
```

## Example: Odoo 18 report "Print" button

The Odoo developer registers a report handler. It runs when a user clicks **Print** on a PDF report. If it returns `true`, the document was sent to the printer. If it returns `false`, Odoo downloads the PDF as usual, which makes that the fallback whenever the URL isn't set or the app can't be reached.

```js
/** @odoo-module **/
import { registry } from "@web/core/registry";
import { session } from "@web/session";

registry.category("ir.actions.report handlers").add("thermal_direct_print", async (action, options, env) => {
    const cfg = session.direct_print;            // { url, token } exposed by your module
    if (!cfg?.url || action.report_type !== "qweb-pdf") return false;
    try {
        const ids = action.context?.active_ids || [];
        const context = encodeURIComponent(JSON.stringify(action.context || {}));
        const reportUrl = action.data && Object.keys(action.data).length
            ? `/report/pdf/${action.report_name}?options=${encodeURIComponent(JSON.stringify(action.data))}&context=${context}`
            : `/report/pdf/${action.report_name}/${ids.join(",")}?context=${context}`;
        const pdf = await (await fetch(reportUrl)).blob();   // stays in memory, never saved
        const response = await fetch(cfg.url, {
            method: "POST",
            headers: { "Content-Type": "application/pdf", "X-Print-Token": cfg.token },
            body: pdf,
        });
        if (!response.ok) return false;
        env.services.notification.add("Sent to printer", { type: "success" });
        return true;
    } catch {
        return false;                             // not reachable → normal download
    }
});
```

## Print quality tips

- Use a narrow paper format in Odoo (80 mm or 58 mm) for receipts. The app also accepts A4 PDFs: it crops the empty margins and scales the content to the paper width, but small A4 text gets smaller on a 58 mm roll.
- Keep **Image mode** on **Sharp text** (the default) for invoices, receipts and labels. Use **Photos / logos** only for image-heavy documents.
- In the app, open a job from the history list to see the exact dots that will be printed.

## Testing with curl

```sh
adb forward tcp:8089 tcp:8089          # from a PC with the phone on USB
curl http://127.0.0.1:8089/status
curl -H "X-Print-Token: <token>" -H "Content-Type: application/pdf" \
     --data-binary @invoice.pdf "http://127.0.0.1:8089/print?copies=1"
curl -H "X-Print-Token: <token>" http://127.0.0.1:8089/jobs/1
```
