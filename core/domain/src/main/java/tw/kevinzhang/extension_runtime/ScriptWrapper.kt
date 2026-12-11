package tw.kevinzhang.extension_runtime

import com.google.gson.Gson
import com.google.gson.JsonParser

fun buildWrappedScript(
    script: String,
    credential: ExtensionCredential,
    syncContext: ExtensionSyncContext,
    gson: Gson,
): String {
    val scriptLiteral = gson.toJson(script)
    val credentialLiteral = requireNotNull(canonicalCredentialJson(credential.json, gson)) {
        "stored credential JSON is invalid"
    }
    val syncContextLiteral = gson.toJson(syncContext)
    return """
        (async function() {
            'use strict';
            window.fetch = undefined;
            window.XMLHttpRequest = undefined;
            const __pending = new Map();
            let __nextRequestId = 1;
            window.__sdkResolve = function(id, payloadJson, errorJson) {
                const pending = __pending.get(id);
                if (!pending) return;
                __pending.delete(id);
                if (errorJson !== null) pending.reject(JSON.parse(errorJson));
                else pending.resolve(JSON.parse(payloadJson));
            };
            const request = function(options) {
                return new Promise(function(resolve, reject) {
                    const id = String(__nextRequestId++);
                    __pending.set(id, { resolve: resolve, reject: reject });
                    try {
                        __native_http__.request(id, JSON.stringify(options || {}));
                    } catch (bridgeError) {
                        __pending.delete(id);
                        reject({
                            origin: 'NATIVE_BRIDGE',
                            code: 'BRIDGE_ERROR',
                            message: 'native HTTP bridge invocation failed',
                            bridgeError: bridgeError
                        });
                    }
                });
            };
            const http = Object.freeze({
                request: request,
                all: function(requests) { return Promise.all(requests.map(request)); },
                allSettled: function(requests) {
                    return Promise.all(requests.map(function(item) {
                        return request(item).then(
                            function(value) { return { status: 'fulfilled', value: value }; },
                            function(reason) { return { status: 'rejected', reason: reason }; }
                        );
                    }));
                }
            });
            const __browserPending = new Map();
            let __nextBrowserRequestId = 1;
            window.__sdkBrowserResolve = function(id, payloadJson, errorJson) {
                const pending = __browserPending.get(id);
                if (!pending) return;
                __browserPending.delete(id);
                if (errorJson !== null) pending.reject(JSON.parse(errorJson));
                else pending.resolve(JSON.parse(payloadJson));
            };
            const browserCall = function(method, options) {
                return new Promise(function(resolve, reject) {
                    const id = String(__nextBrowserRequestId++);
                    __browserPending.set(id, { resolve: resolve, reject: reject });
                    try {
                        if (method === 'open') {
                            __native_browser__.open(id, JSON.stringify(options || {}));
                        } else if (method === 'post') {
                            __native_browser__.post(id, JSON.stringify(options || {}));
                        } else {
                            __native_browser__.request(id, JSON.stringify(options || {}));
                        }
                    } catch (bridgeError) {
                        __browserPending.delete(id);
                        reject({
                            origin: 'NATIVE_BRIDGE',
                            code: 'BRIDGE_ERROR',
                            message: 'native browser bridge invocation failed',
                            bridgeError: bridgeError
                        });
                    }
                });
            };
            const browser = Object.freeze({
                open: function(options) { return browserCall('open', options); },
                post: function(options) { return browserCall('post', options); },
                request: function(options) { return browserCall('request', options); },
                close: function() {
                    __browserPending.forEach(function(pending) {
                        pending.reject({ code: 'BROWSER_CLOSED', message: 'browser session closed' });
                    });
                    __browserPending.clear();
                    __native_browser__.close();
                }
            });
            const deepFreeze = function(value) {
                if (value === null || typeof value !== 'object' || Object.isFrozen(value)) return value;
                Object.getOwnPropertyNames(value).forEach(function(name) {
                    deepFreeze(value[name]);
                });
                return Object.freeze(value);
            };
            const diagnosticText = function(value, fallback) {
                try {
                    return String(value);
                } catch (_) {
                    return fallback;
                }
            };
            const diagnosticRead = function(value, name) {
                try {
                    return { ok: true, value: value[name] };
                } catch (readError) {
                    return {
                        ok: false,
                        error: diagnosticText(readError, '[unprintable-property-error]')
                    };
                }
            };
            const diagnosticValue = function(value, seen, depth) {
                try {
                    if (value === null || value === undefined) {
                        return value === undefined ? '[undefined]' : null;
                    }
                    const type = typeof value;
                    if (type === 'string' || type === 'boolean') return value;
                    if (type === 'number') return Number.isFinite(value) ? value : diagnosticText(value, '[number]');
                    if (type === 'bigint' || type === 'symbol' || type === 'function') {
                        return diagnosticText(value, '[unprintable-' + type + ']');
                    }
                    if (depth > 12) return '[max-depth]';
                    if (seen.indexOf(value) !== -1) return '[circular]';
                    seen.push(value);
                    let names;
                    try {
                        names = Object.getOwnPropertyNames(value);
                    } catch (propertyNamesError) {
                        seen.pop();
                        return {
                            '[property-names-error]': diagnosticText(
                                propertyNamesError,
                                '[unprintable-property-names-error]'
                            )
                        };
                    }
                    let result;
                    try {
                        result = Array.isArray(value) ? [] : {};
                    } catch (arrayCheckError) {
                        result = {
                            '[array-check-error]': diagnosticText(
                                arrayCheckError,
                                '[unprintable-array-check-error]'
                            )
                        };
                    }
                    names.forEach(function(name) {
                        const property = diagnosticRead(value, name);
                        result[name] = property.ok
                            ? diagnosticValue(property.value, seen, depth + 1)
                            : '[property-error: ' + property.error + ']';
                    });
                    seen.pop();
                    return result;
                } catch (diagnosticError) {
                    return {
                        '[diagnostic-error]': diagnosticText(
                            diagnosticError,
                            '[unprintable-diagnostic-error]'
                        )
                    };
                }
            };
            const sdk = Object.freeze({
                credential: deepFreeze($credentialLiteral),
                sync: deepFreeze($syncContextLiteral),
                http: http,
                browser: browser
            });
            try {
                const result = await eval($scriptLiteral);
                __result_bridge__.onResult(JSON.stringify(result));
            } catch (error) {
                const isObject = (typeof error === 'object' && error !== null) ||
                    typeof error === 'function';
                const codeProperty = isObject
                    ? diagnosticRead(error, 'code')
                    : { ok: true, value: null };
                const messageProperty = isObject
                    ? diagnosticRead(error, 'message')
                    : { ok: true, value: null };
                const stackProperty = isObject
                    ? diagnosticRead(error, 'stack')
                    : { ok: true, value: null };
                const originProperty = isObject
                    ? diagnosticRead(error, 'origin')
                    : { ok: true, value: null };
                const code = codeProperty.ok && typeof codeProperty.value === 'string'
                    ? codeProperty.value : null;
                const stack = stackProperty.ok && typeof stackProperty.value === 'string'
                    ? stackProperty.value : '';
                const match = stack.match(/:(\\d+):(\\d+)/);
                const frame = match ? ('line ' + match[1] + ', column ' + match[2]) : null;
                const thrown = diagnosticValue(error, [], 0);
                const message = messageProperty.ok && typeof messageProperty.value === 'string'
                    ? messageProperty.value
                    : (typeof error === 'string'
                        ? error
                        : diagnosticText(error, '[unprintable-thrown-value]'));
                const origin = originProperty.ok && originProperty.value === 'NATIVE_BRIDGE'
                    ? 'NATIVE_BRIDGE' : 'SCRIPT';
                let diagnosticJson;
                try {
                    diagnosticJson = JSON.stringify({
                        origin: origin,
                        code: code,
                        message: message,
                        stack: stack,
                        frame: frame,
                        thrown: thrown
                    });
                } catch (serializationError) {
                    diagnosticJson = JSON.stringify({
                        origin: 'SCRIPT',
                        code: null,
                        message: '[diagnostic serialization failed]',
                        stack: '',
                        frame: null,
                        thrown: {
                            '[serialization-error]': diagnosticText(
                                serializationError,
                                '[unprintable-serialization-error]'
                            )
                        }
                    });
                }
                __result_bridge__.onError(diagnosticJson);
            } finally {
                browser.close();
            }
        })();
    """.trimIndent()
}

fun canonicalCredentialJson(json: String, gson: Gson): String? {
    return try {
        val element = JsonParser.parseString(json)
        if (!element.isJsonObject) return null
        val credential = element.asJsonObject
        if (credential.entrySet().any { (_, value) -> !value.isJsonPrimitive || !value.asJsonPrimitive.isString }) {
            return null
        }
        gson.toJson(credential)
    } catch (e: Exception) {
        null
    }
}
