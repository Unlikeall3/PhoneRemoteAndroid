/* Мост между страницей Phone Remote и приложением Android (подставляется при каждой загрузке страницы). */
(function () {
    'use strict';
    if (window.__prBridge || !window.PRApp) return;
    window.__prBridge = true;
    var A = window.PRApp;

    // ---------- вибрация (navigator.vibrate в приложении идёт в системный вибромотор) ----------
    navigator.vibrate = function (p) {
        try { A.vibrate(JSON.stringify(Array.isArray(p) ? p : [p])); } catch (e) { }
        return true;
    };
    // короткий отклик на каждое нажатие кнопки (если в настройках страницы вибрация не выключена)
    document.addEventListener('pointerdown', function (e) {
        if (e.pointerType === 'mouse') return;
        try { if (typeof UI !== 'undefined' && UI && UI.hap === false) return; } catch (_) { }
        var t = e.target;
        if (t && t.closest && t.closest('button,a,[role=button],summary,select,label,.tab,input[type=checkbox],input[type=radio]')) {
            try { A.vibrate('[12]'); } catch (_) { }
        }
    }, true);

    // ---------- буфер обмена (в http-странице navigator.clipboard недоступен) ----------
    if (!navigator.clipboard) {
        try {
            Object.defineProperty(navigator, 'clipboard', {
                configurable: true,
                value: {
                    readText: function () { return Promise.resolve(String(A.readClipboard() || '')); },
                    writeText: function (t) { A.writeClipboard(String(t == null ? '' : t)); return Promise.resolve(); }
                }
            });
        } catch (e) { }
    }

    // ---------- распознавание речи: Web Speech API → системный распознаватель Android ----------
    if (!window.SpeechRecognition && !window.webkitSpeechRecognition) {
        var SR = function () { this.lang = 'ru-RU'; this.interimResults = true; this.continuous = false; this.maxAlternatives = 1; };
        SR.prototype.start = function () { window.__prSR = this; A.startSpeech(this.lang || 'ru-RU'); };
        SR.prototype.stop = SR.prototype.abort = function () { A.stopSpeech(); };
        window.__prSpeech = function (type, text, fin) {
            var r = window.__prSR;
            if (!r) return;
            try {
                if (type === 'start') { if (r.onstart) r.onstart(); }
                else if (type === 'result') {
                    var item = [{ transcript: text, confidence: 1 }];
                    item.isFinal = !!fin;
                    if (r.onresult) r.onresult({ resultIndex: 0, results: [item] });
                }
                else if (type === 'error') { if (r.onerror) r.onerror({ error: text }); }
                else if (type === 'end') { window.__prSR = null; if (r.onend) r.onend(); }
            } catch (e) { }
        };
        window.SpeechRecognition = window.webkitSpeechRecognition = SR;
    }

    // ---------- скачивание файлов ----------
    function saveBlob(href, name) {
        fetch(href).then(function (r) { return r.blob(); }).then(function (b) {
            var CH = 768 * 1024, off = 0;
            A.beginSave(name || 'download', b.type || '');
            function next() {
                if (off >= b.size) { A.endSave(); return; }
                var rd = new FileReader();
                rd.onload = function () {
                    var s = String(rd.result), i = s.indexOf(',');
                    A.appendSave(i >= 0 ? s.slice(i + 1) : '');
                    off += CH;
                    next();
                };
                rd.onerror = function () { A.abortSave(); };
                rd.readAsDataURL(b.slice(off, off + CH));
            }
            next();
        }).catch(function (e) { try { A.toast('Не удалось сохранить: ' + e); } catch (_) { } });
    }
    window.__prSaveBlob = saveBlob;

    function handle(a, ev) {
        var href = a.href || '', name = a.getAttribute('download') || '';
        if (/^(blob|data):/i.test(href)) {
            if (ev) { ev.preventDefault(); ev.stopPropagation(); }
            saveBlob(href, name || 'download');
            return true;
        }
        if (/^https?:/i.test(href)) {
            if (ev) { ev.preventDefault(); ev.stopPropagation(); }
            A.download(href, name);        // пустое имя — приложение возьмёт его из заголовка Content-Disposition
            return true;
        }
        return false;
    }
    document.addEventListener('click', function (ev) {
        var a = ev.target && ev.target.closest ? ev.target.closest('a[download]') : null;
        if (a) handle(a, ev);
    }, true);
    var origClick = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
        if (this.hasAttribute('download') && handle(this, null)) return;
        return origClick.call(this);
    };
})();
