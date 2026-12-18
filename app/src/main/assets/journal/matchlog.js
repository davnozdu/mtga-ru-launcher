/*
 * MTGA RU — разбор журнала партии из лога MTG Arena (Player.log / захват logcat на Android).
 *
 * Только то, что игрок и так видит в клиенте: лог содержит лишь информацию, которую сервер
 * игры отправил этому клиенту. Дополнительно мы отбрасываем всё, что помечено скрытым
 * (Visibility_Private/Hidden у чужих карт), и не показываем карты соперника в руке и
 * библиотеке, пока они не открыты.
 *
 * Ресурсы: разбор инкрементальный (с байтового смещения), без регулярок по всему тексту;
 * JSON.parse вызывается только для записей с событиями матча.
 *
 * Один файл для лаунчера Android и для настольной версии (mtga-ru-desktop). Без зависимостей.
 */
(function (root) {
  'use strict';

  var MARKERS = ['greToClientEvent', 'matchGameRoomStateChangedEvent'];
  var MAX_ENTRY = 48 * 1024 * 1024;     // защитный предел одной записи
  var HEADER = '[UnityCrossThreadLogger]';

  /* ------------------------------------------------------------------ байты → строки */

  /**
   * Режет поток байт на строки и собирает из них JSON-записи. Смещения — в байтах файла,
   * чтобы следующий раз продолжить с того же места.
   * kind: 'player' — Player.log (строки соединяются через \n);
   *       'logcat' — захват logcat -v raw: длинное сообщение Android режет на куски,
   *                  поэтому куски внутри записи склеиваются без перевода строки.
   */
  function Scanner(kind, onEntry) {
    this.kind = kind || 'player';
    this.onEntry = onEntry;
    this.decoder = typeof TextDecoder !== 'undefined' ? new TextDecoder('utf-8') : null;
    this.rest = null;            // хвост прошлого куска без \n (Uint8Array)
    this.restOffset = 0;
    this.acc = null;             // собираемая запись: {parts, len, offset, depth, inStr, esc}
    this.lastHeader = '';
  }

  Scanner.prototype.decode = function (bytes) {
    if (this.decoder) return this.decoder.decode(bytes);
    return Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength).toString('utf8');
  };

  /** Скан глубины скобок со строками и экранированием. Возвращает индекс закрытия или -1. */
  function scanDepth(s, from, st) {
    for (var i = from; i < s.length; i++) {
      var c = s.charCodeAt(i);
      if (st.inStr) {
        if (st.esc) st.esc = false;
        else if (c === 92) st.esc = true;        // \
        else if (c === 34) st.inStr = false;     // "
      } else if (c === 34) st.inStr = true;
      else if (c === 123) st.depth++;            // {
      else if (c === 125) {                      // }
        st.depth--;
        if (st.depth === 0) return i;
      }
    }
    return -1;
  }

  function hasMarker(s) {
    for (var i = 0; i < MARKERS.length; i++) if (s.indexOf(MARKERS[i]) >= 0) return true;
    return false;
  }

  Scanner.prototype.finishEntry = function (text, offset) {
    if (!hasMarker(text)) return;
    var obj;
    try {
      obj = JSON.parse(text);
    } catch (e) {
      return;   // битая запись (обрезана при записи) — пропускаем, не ломая остальное
    }
    this.onEntry(obj, offset, this.lastHeader);
  };

  Scanner.prototype.line = function (s, offset) {
    if (this.acc) {
      var a = this.acc;
      if (this.kind === 'player' && s.lastIndexOf(HEADER, 0) === 0) {
        this.acc = null;                    // запись оборвалась новой — выбрасываем
      } else {
        var piece = this.kind === 'logcat' ? s : '\n' + s;
        var end = scanDepth(piece, 0, a);
        if (end >= 0) {
          a.parts.push(piece.substring(0, end + 1));
          this.acc = null;
          this.finishEntry(a.parts.join(''), a.offset);
          return;
        }
        a.parts.push(piece);
        a.len += piece.length;
        if (a.len > MAX_ENTRY) this.acc = null;
        return;
      }
    }
    if (s.lastIndexOf(HEADER, 0) === 0) this.lastHeader = s;
    var b = s.indexOf('{');
    if (b < 0) return;
    // Быстрый путь: целая запись в одной строке. Без маркера даже не разбираем.
    var t = s.length;
    while (t > b && (s.charCodeAt(t - 1) === 32 || s.charCodeAt(t - 1) === 13)) t--;
    if (s.charCodeAt(t - 1) === 125) {
      if (!hasMarker(s)) return;
      var body = s.substring(b, t);
      try {
        this.onEntry(JSON.parse(body), offset, this.lastHeader);
        return;
      } catch (e) {
        // в строке не один объект или лишний текст — дальше полным сканом
      }
    }
    var st = { parts: null, len: 0, offset: offset, depth: 0, inStr: false, esc: false };
    var close = scanDepth(s, b, st);
    if (close >= 0) {
      this.finishEntry(s.substring(b, close + 1), offset);
      return;
    }
    st.parts = [s.substring(b)];
    st.len = s.length - b;
    this.acc = st;
  };

  /**
   * Принимает очередной кусок файла (Uint8Array), начиная с байта offset.
   * Возвращает смещение, до которого всё прочитано целыми строками.
   */
  Scanner.prototype.push = function (bytes, offset) {
    var buf = bytes, base = offset;
    if (this.rest) {
      var joined = new Uint8Array(this.rest.length + bytes.length);
      joined.set(this.rest, 0);
      joined.set(bytes, this.rest.length);
      buf = joined;
      base = this.restOffset;
      this.rest = null;
    }
    var start = 0;
    for (var i = 0; i < buf.length; i++) {
      if (buf[i] !== 10) continue;
      var end = i;
      if (end > start && buf[end - 1] === 13) end--;
      if (end > start) this.line(this.decode(buf.subarray(start, end)), base + start);
      start = i + 1;
    }
    if (start < buf.length) {
      this.rest = buf.slice(start);
      this.restOffset = base + start;
    }
    return base + start;
  };

  // При сохранении смещения между запусками не теряем начало JSON,
  // если буфер записи на диск оборвался посреди многострочного события.
  Scanner.prototype.safeOffset = function (readTo) {
    return this.acc ? Math.min(readTo, this.acc.offset) : readTo;
  };

  /* ------------------------------------------------------------------ модель матча */

  var ZT = {   // ZoneType_* → короткое имя
    ZoneType_Hand: 'hand', ZoneType_Library: 'library', ZoneType_Battlefield: 'battlefield',
    ZoneType_Graveyard: 'graveyard', ZoneType_Exile: 'exile', ZoneType_Stack: 'stack',
    ZoneType_Limbo: 'limbo', ZoneType_Command: 'command', ZoneType_Revealed: 'revealed',
    ZoneType_Pending: 'pending', ZoneType_Sideboard: 'sideboard', ZoneType_Suppressed: 'suppressed'
  };
  var PUBLIC_ZONES = { battlefield: 1, graveyard: 1, exile: 1, stack: 1, command: 1, revealed: 1 };
  var COLOR = { CardColor_White: 'W', CardColor_Blue: 'U', CardColor_Black: 'B', CardColor_Red: 'R', CardColor_Green: 'G' };
  var TYPE = {
    CardType_Creature: 'creature', CardType_Land: 'land', CardType_Instant: 'instant',
    CardType_Sorcery: 'sorcery', CardType_Enchantment: 'enchantment', CardType_Artifact: 'artifact',
    CardType_Planeswalker: 'planeswalker', CardType_Battle: 'battle', CardType_Kindred: 'kindred'
  };

  function detail(ann, key) {
    var d = ann.details;
    if (!d) return undefined;
    for (var i = 0; i < d.length; i++) {
      if (d[i].key !== key) continue;
      if (d[i].valueInt32 && d[i].valueInt32.length) return d[i].valueInt32[0];
      if (d[i].valueString && d[i].valueString.length) return d[i].valueString[0];
      if (d[i].valueUint32 && d[i].valueUint32.length) return d[i].valueUint32[0];
      return undefined;
    }
    return undefined;
  }

  function hasType(ann, t) {
    var ty = ann.type;
    if (!ty) return false;
    if (typeof ty === 'string') return ty === t;
    for (var i = 0; i < ty.length; i++) if (ty[i] === t) return true;
    return false;
  }

  function parseTs(v, header) {
    if (v !== undefined && v !== null && v !== '') {
      var n = Number(v);
      if (isFinite(n)) {
        if (n > 1e16) return Math.round((n - 621355968000000000) / 10000);   // .NET ticks
        if (n > 1e11) return Math.round(n);                                  // мс
        if (n > 1e9) return Math.round(n * 1000);                            // с
      } else {
        var d = Date.parse(v);
        if (isFinite(d)) return d;
      }
    }
    if (header) {
      var m = header.match(/(\d{1,2})[\/.](\d{1,2})[\/.](\d{4})[ ,]+(\d{1,2}):(\d{2}):(\d{2})\s*(AM|PM)?/i);
      if (m) {
        var h = +m[4];
        if (m[7]) { h = h % 12; if (/PM/i.test(m[7])) h += 12; }
        var a = +m[1], b = +m[2];
        // порядок день/месяц зависит от локали; если первое число > 12 — это день
        var mon = a > 12 ? b : a, day = a > 12 ? a : b;
        var t = new Date(+m[3], mon - 1, day, h, +m[5], +m[6]).getTime();
        if (isFinite(t)) return t;
      }
    }
    return 0;
  }

  /** Состояние разбора: матчи, текущая игра, объекты. Сохранять не нужно: см. safeOffset. */
  function Parser(opts) {
    opts = opts || {};
    this.matches = {};          // matchId → match
    this.order = [];
    this.cur = null;            // текущая игра {match, game, objects, zones, ...}
    this.onMatch = opts.onMatch || null;
    this.room = {};             // matchId → данные комнаты (имена, формат, итог)
  }

  Parser.prototype.match = function (id, offset, ts) {
    var m = this.matches[id];
    if (!m) {
      m = {
        id: id, startOffset: offset, startedAt: ts || 0, endedAt: 0, eventId: '',
        mySeat: 0, myTeam: 0, oppName: '', myName: '', games: [], result: '', complete: false,
        cards: {}   // grpId → {c: 'WU', ty: ['creature'], tok: 1, own: 'me'|'opp'}
      };
      this.matches[id] = m;
      this.order.push(id);
    }
    return m;
  };

  Parser.prototype.entry = function (obj, offset, header) {
    var ts = parseTs(obj.timestamp, header);
    if (obj.matchGameRoomStateChangedEvent) this.roomEvent(obj.matchGameRoomStateChangedEvent, offset, ts);
    var g = obj.greToClientEvent;
    if (g && g.greToClientMessages) {
      for (var i = 0; i < g.greToClientMessages.length; i++) this.gre(g.greToClientMessages[i], offset, ts);
    }
  };

  Parser.prototype.roomEvent = function (ev, offset, ts) {
    var info = ev.gameRoomInfo || {};
    var cfg = info.gameRoomConfig || {};
    var id = cfg.matchId;
    if (!id) return;
    var m = this.match(id, offset, ts);
    var rp = cfg.reservedPlayers || [];
    for (var i = 0; i < rp.length; i++) {
      if (rp[i].eventId && !m.eventId) m.eventId = rp[i].eventId;
    }
    m._players = rp;
    this.namePlayers(m);
    var fr = info.finalMatchResult;
    if (fr && fr.resultList) {
      for (var j = 0; j < fr.resultList.length; j++) {
        var r = fr.resultList[j];
        if (r.scope === 'MatchScope_Match') {
          m.result = this.resultFor(m, r);
          m.reason = fr.matchCompletedReason || r.reason || '';
        }
      }
      m.complete = true;
      m.endedAt = ts || m.endedAt;
      this.emit(m);
    }
    if (info.stateType === 'MatchGameRoomStateType_MatchCompleted') {
      m.complete = true;
      m.endedAt = ts || m.endedAt;
      this.emit(m);
    }
  };

  Parser.prototype.namePlayers = function (m) {
    if (!m._players || !m.mySeat) return;
    for (var i = 0; i < m._players.length; i++) {
      var p = m._players[i];
      if (p.systemSeatId === m.mySeat) {
        m.myName = p.playerName || m.myName;
        if (p.teamId) m.myTeam = p.teamId;
      } else if (p.playerName) m.oppName = p.playerName;
    }
  };

  Parser.prototype.resultFor = function (m, r) {
    if (r.result === 'ResultType_Draw') return 'draw';
    if (r.result !== 'ResultType_WinLoss' && r.winningTeamId === undefined) return '';
    var team = m.myTeam || m.mySeat;
    if (!team) return '';
    return r.winningTeamId === team ? 'win' : 'loss';
  };

  Parser.prototype.emit = function (m) {
    if (this.onMatch) this.onMatch(m);
  };

  /** Новая игра матча (или первая). */
  Parser.prototype.startGame = function (m, number, seat) {
    var game = {
      n: number || (m.games.length + 1), seat: seat, deck: [], side: [], turns: [], result: '',
      reason: '', opp: {}, mine: {}, life0: {}, mull: {}, onPlay: 0
    };
    m.games.push(game);
    this.cur = {
      m: m, g: game, objects: {}, zones: {}, players: {}, seen: {}, ann: {}, turn: 0, active: 0,
      attacking: {}, blocking: {}, stackSeen: {}, lastPhase: ''
    };
    return this.cur;
  };

  Parser.prototype.gre = function (msg, offset, ts) {
    var seat = msg.systemSeatIds && msg.systemSeatIds.length ? msg.systemSeatIds[0] : 0;
    if (msg.type === 'GREMessageType_ConnectResp' && msg.connectResp) {
      this.pendingDeck = msg.connectResp.deckMessage || null;
      this.pendingSeat = seat;
      return;
    }
    var gsm = msg.gameStateMessage;
    if (!gsm) return;
    var gi = gsm.gameInfo;
    var c = this.cur;
    if (gi && gi.matchID) {
      var m = this.match(gi.matchID, offset, ts);
      if (seat && !m.mySeat) {
        m.mySeat = seat;
        this.namePlayers(m);
      }
      var num = gi.gameNumber || 1;
      if (!c || c.m !== m || c.g.n !== num) {
        // та же игра могла уже начаться (повторное подключение) — ищем её
        var found = null;
        for (var i = 0; i < m.games.length; i++) if (m.games[i].n === num) found = m.games[i];
        if (found && c && c.g === found) {
          // ничего
        } else if (found) {
          c = this.startGame(m, num, seat || m.mySeat);
          m.games.pop();
          c.g = found;
        } else {
          c = this.startGame(m, num, seat || m.mySeat);
          var dm = this.pendingDeck;
          if (dm) {
            c.g.deck = (dm.deckCards || []).slice();
            c.g.side = (dm.sideboardCards || []).slice();
            this.pendingDeck = null;
          }
        }
        this.cur = c;
      }
      if (!m.startedAt && ts) m.startedAt = ts;
    }
    if (!c) return;   // события до начала матча в этом куске лога
    this.apply(c, gsm, ts);
  };

  Parser.prototype.opp = function (c, seatId) {
    return seatId && seatId !== c.g.seat;
  };

  /** Номер карты, если она видна этому игроку. Скрытое у соперника — 0. */
  Parser.prototype.visGrp = function (c, o) {
    if (!o || !o.grpId) return 0;
    if (o.type && o.type !== 'GameObjectType_Card' && o.type !== 'GameObjectType_Token') return 0;
    var owner = o.controllerSeatId || o.ownerSeatId;
    if (this.opp(c, owner)) {
      if (o.visibility === 'Visibility_Private' || o.visibility === 'Visibility_Hidden') return 0;
      var z = c.zones[o.zoneId];
      if (z && !PUBLIC_ZONES[z.t] && o.visibility !== 'Visibility_Public' && o.visibility !== 'Visibility_Revealed') return 0;
    }
    return o.grpId;
  };

  Parser.prototype.noteCard = function (c, o, grp) {
    var m = c.m;
    if (!grp || m.cards[grp]) return;
    var info = {};
    if (o.color && o.color.length) {
      var s = '';
      for (var i = 0; i < o.color.length; i++) s += COLOR[o.color[i]] || '';
      info.c = s;
    }
    if (o.cardTypes && o.cardTypes.length) {
      info.ty = [];
      for (var j = 0; j < o.cardTypes.length; j++) if (TYPE[o.cardTypes[j]]) info.ty.push(TYPE[o.cardTypes[j]]);
    }
    if (o.type === 'GameObjectType_Token') info.tok = 1;
    m.cards[grp] = info;
  };

  Parser.prototype.ev = function (c, e) {
    var turns = c.g.turns;
    if (!turns.length) turns.push({ n: 0, active: 0, ev: [], snap: null });
    turns[turns.length - 1].ev.push(e);
  };

  Parser.prototype.grpOf = function (c, id) {
    var o = c.objects[id];
    return o ? this.visGrp(c, o) : 0;
  };

  Parser.prototype.seatOf = function (c, id) {
    var o = c.objects[id];
    return o ? (o.controllerSeatId || o.ownerSeatId || 0) : 0;
  };

  Parser.prototype.snapshot = function (c) {
    var snap = { life: {}, hand: {}, lib: {}, gy: {}, bf: [] };
    for (var sid in c.players) {
      var p = c.players[sid];
      snap.life[sid] = p.lifeTotal;
    }
    for (var zid in c.zones) {
      var z = c.zones[zid];
      var n = z.ids ? z.ids.length : 0;
      if (z.t === 'hand') snap.hand[z.owner] = n;
      else if (z.t === 'library') snap.lib[z.owner] = n;
      else if (z.t === 'graveyard') snap.gy[z.owner] = n;
      else if (z.t === 'battlefield' && z.ids) {
        for (var i = 0; i < z.ids.length; i++) {
          var o = c.objects[z.ids[i]];
          if (!o) continue;
          var g = this.visGrp(c, o);
          if (!g) continue;
          var it = { g: g, s: o.controllerSeatId || o.ownerSeatId };
          if (o.isTapped) it.tap = 1;
          if (o.power && o.toughness) { it.p = o.power.value || 0; it.t = o.toughness.value || 0; }
          if (o.type === 'GameObjectType_Token') it.tok = 1;
          if (o.attackState === 'AttackState_Attacking') it.atk = 1;
          if (o.counters && o.counters.length) it.cnt = o.counters.length;
          snap.bf.push(it);
        }
      }
    }
    // моя рука видна мне — показываю её в разборе; руку соперника — только числом
    snap.myHand = [];
    for (var zid2 in c.zones) {
      var hz = c.zones[zid2];
      if (hz.t === 'hand' && hz.owner === c.g.seat && hz.ids) {
        for (var k = 0; k < hz.ids.length; k++) {
          var ho = c.objects[hz.ids[k]];
          if (ho && ho.grpId) snap.myHand.push(ho.grpId);
        }
      }
    }
    return snap;
  };

  Parser.prototype.apply = function (c, gsm, ts) {
    var i;
    // игроки и жизнь
    if (gsm.players) {
      for (i = 0; i < gsm.players.length; i++) {
        var p = gsm.players[i];
        var sid = p.systemSeatNumber || p.controllerSeatId;
        if (!sid) continue;
        var prev = c.players[sid];
        if (p.teamId && sid === c.g.seat) c.m.myTeam = p.teamId;
        if (prev && p.lifeTotal !== undefined && prev.lifeTotal !== undefined && p.lifeTotal !== prev.lifeTotal) {
          this.ev(c, { t: 'life', s: sid, from: prev.lifeTotal, to: p.lifeTotal });
        }
        if (!prev && p.lifeTotal !== undefined) c.g.life0[sid] = p.lifeTotal;
        if (p.mulliganCount) c.g.mull[sid] = p.mulliganCount;
        c.players[sid] = { lifeTotal: p.lifeTotal !== undefined ? p.lifeTotal : (prev ? prev.lifeTotal : undefined) };
      }
    }
    if (gsm.zones) {
      for (i = 0; i < gsm.zones.length; i++) {
        var z = gsm.zones[i];
        c.zones[z.zoneId] = { t: ZT[z.type] || z.type, owner: z.ownerSeatId || 0, ids: z.objectInstanceIds || [] };
      }
    }
    var fresh = [];
    if (gsm.gameObjects) {
      for (i = 0; i < gsm.gameObjects.length; i++) {
        var o = gsm.gameObjects[i];
        var old = c.objects[o.instanceId];
        c.objects[o.instanceId] = o;
        fresh.push([o, old]);
      }
    }
    if (gsm.diffDeletedInstanceIds) {
      for (i = 0; i < gsm.diffDeletedInstanceIds.length; i++) delete c.objects[gsm.diffDeletedInstanceIds[i]];
    }

    // ход
    var ti = gsm.turnInfo;
    if (ti && ti.turnNumber && ti.turnNumber !== c.turn) {
      c.turn = ti.turnNumber;
      c.active = ti.activePlayer || 0;
      if (c.turn === 1 && c.active) c.g.onPlay = c.active;
      c.attacking = {};
      c.blocking = {};
      c.g.turns.push({ n: c.turn, active: c.active, ev: [], snap: this.snapshot(c) });
    }
    if (ti && ti.phase) c.lastPhase = ti.phase;

    // карты: что видно, атаки, блоки, способности
    for (i = 0; i < fresh.length; i++) {
      var ob = fresh[i][0], before = fresh[i][1];
      var g = this.visGrp(c, ob);
      var seat = ob.controllerSeatId || ob.ownerSeatId;
      if (g) {
        this.noteCard(c, ob, g);
        if (ob.type !== 'GameObjectType_Token') {
          var bag = this.opp(c, ob.ownerSeatId || seat) ? c.g.opp : c.g.mine;
          if (!bag[g]) bag[g] = c.turn || 1;
        }
      }
      if (ob.attackState === 'AttackState_Attacking' && !c.attacking[ob.instanceId] && g) {
        c.attacking[ob.instanceId] = 1;
        var tgt = ob.attackInfo && ob.attackInfo.targetId;
        this.ev(c, { t: 'attack', s: seat, g: g, to: tgt && c.players[tgt] ? 'p' + tgt : (tgt ? this.grpOf(c, tgt) : 0) });
      }
      if (ob.blockState === 'BlockState_Blocking' && !c.blocking[ob.instanceId] && g) {
        c.blocking[ob.instanceId] = 1;
        var ats = ob.blockInfo && ob.blockInfo.attackerIds;
        this.ev(c, { t: 'block', s: seat, g: g, vs: ats && ats.length ? this.grpOf(c, ats[0]) : 0 });
      }
      if (ob.type === 'GameObjectType_Ability' && !before && !c.stackSeen[ob.instanceId]) {
        var zz = c.zones[ob.zoneId];
        if (zz && zz.t === 'stack' && ob.objectSourceGrpId) {
          c.stackSeen[ob.instanceId] = 1;
          var srcG = ob.objectSourceGrpId;
          // способность чужой скрытой карты (например, из руки) не раскрываем
          var parent = ob.parentId ? c.objects[ob.parentId] : null;
          if (parent && this.opp(c, seat) && !this.visGrp(c, parent)) srcG = 0;
          this.ev(c, { t: 'ability', s: seat, g: srcG });
        }
      }
    }

    // аннотации: перемещения, урон
    var anns = gsm.annotations || [];
    for (i = 0; i < anns.length; i++) {
      var a = anns[i];
      if (a.id !== undefined) {
        if (c.ann[a.id]) continue;
        c.ann[a.id] = 1;
      }
      if (hasType(a, 'AnnotationType_ZoneTransfer')) this.zoneTransfer(c, a);
      else if (hasType(a, 'AnnotationType_DamageDealt')) {
        var dmg = detail(a, 'damage');
        if (!dmg) continue;
        var src = this.grpOf(c, a.affectorId);
        var ss = this.seatOf(c, a.affectorId);
        var ids = a.affectedIds || [];
        for (var k = 0; k < ids.length; k++) {
          var to = c.players[ids[k]] ? 'p' + ids[k] : this.grpOf(c, ids[k]);
          this.ev(c, { t: 'dmg', s: ss, g: src, to: to, n: dmg });
        }
      }
    }

    // итог игры
    if (gsm.gameInfo && gsm.gameInfo.results && gsm.gameInfo.stage === 'GameStage_GameOver' && !c.g.result) {
      var rs = gsm.gameInfo.results;
      for (i = 0; i < rs.length; i++) {
        if (rs[i].scope === 'MatchScope_Game') {
          c.g.result = this.resultFor(c.m, rs[i]);
          c.g.reason = rs[i].reason || '';
        } else if (rs[i].scope === 'MatchScope_Match') {
          c.m.result = this.resultFor(c.m, rs[i]);
        }
      }
      c.g.end = this.snapshot(c);
      if (gsm.gameInfo.matchState === 'MatchState_MatchComplete') {
        c.m.complete = true;
        c.m.endedAt = ts || c.m.endedAt;
        this.emit(c.m);
      }
    }
    if (ts) c.m.lastTs = ts;
  };

  var CAT = {
    PlayLand: 'land', CastSpell: 'cast', Resolve: 'resolve', Draw: 'draw', Discard: 'discard',
    Destroy: 'destroy', Sacrifice: 'sacrifice', Exile: 'exile', Countered: 'counter',
    SBA_Damage: 'dies', SBA_ZeroToughness: 'dies', SBA_Deathtouch: 'dies', SBA_ZeroLoyalty: 'dies',
    SBA_UnattachedAura: 'dies', SBA_LegendRule: 'dies', Mill: 'mill', Return: 'return', Put: 'put',
    Surveil: 'surveil', Conjure: 'conjure', Warp: 'warp'
  };

  Parser.prototype.zoneTransfer = function (c, a) {
    var cat = detail(a, 'category') || '';
    var src = c.zones[detail(a, 'zone_src')];
    var dst = c.zones[detail(a, 'zone_dest')];
    var ids = a.affectedIds || [];
    for (var i = 0; i < ids.length; i++) {
      var o = c.objects[ids[i]];
      var g = o ? this.visGrp(c, o) : 0;
      var seat = o ? (o.ownerSeatId || o.controllerSeatId) : (src ? src.owner : 0);
      var kind = CAT[cat] || 'move';
      // Resolve дублирует каст — показываем только итог перманента/заклинания один раз
      if (kind === 'resolve') continue;
      var e = { t: kind, s: seat, g: g };
      if (src) e.from = src.t;
      if (dst) e.dst = dst.t;
      var by = a.affectorId ? this.grpOf(c, a.affectorId) : 0;
      if (by && by !== g) { e.by = by; e.bs = this.seatOf(c, a.affectorId); }
      if (kind === 'surveil' || kind === 'draw') {
        if (this.opp(c, seat)) e.g = 0;   // взятые соперником карты не раскрываем
      }
      if (kind === 'move' && !g && src && dst && !PUBLIC_ZONES[src.t] && !PUBLIC_ZONES[dst.t]) continue;
      this.ev(c, e);
    }
  };

  /**
   * Наименьшее смещение, с которого надо начать разбор в следующий раз: начало самого раннего
   * незаконченного матча (чтобы не потерять его начало), иначе — конец прочитанного.
   */
  Parser.prototype.safeOffset = function (readTo) {
    var min = readTo;
    for (var i = 0; i < this.order.length; i++) {
      var m = this.matches[this.order[i]];
      if (!m.complete && m.startOffset < min) min = m.startOffset;
    }
    return min;
  };

  /** Готовая запись матча для хранения (без служебных полей). */
  function exportMatch(m) {
    var out = {
      v: 1, id: m.id, startedAt: m.startedAt, endedAt: m.endedAt || m.lastTs || 0, eventId: m.eventId,
      mySeat: m.mySeat, oppName: m.oppName, result: m.result, reason: m.reason || '', complete: !!m.complete,
      games: m.games, cards: m.cards
    };
    return out;
  }

  /* ------------------------------------------------------------------ сводка */

  /** Короткий итог: решающие карты соперника и мои, по урону, убийствам и контрам. */
  function summarize(match) {
    var me = match.mySeat;
    var opp = {}, mine = {};
    function add(bag, g, pts, why) {
      if (!g) return;
      var x = bag[g] || (bag[g] = { g: g, pts: 0, dmg: 0, kills: 0, counters: 0, casts: 0 });
      x.pts += pts;
      if (why) x[why] += why === 'dmg' ? pts : 1;
    }
    var turns = 0, myLand = 0, oppLand = 0;
    for (var gi = 0; gi < match.games.length; gi++) {
      var game = match.games[gi];
      turns += game.turns.length ? game.turns[game.turns.length - 1].n : 0;
      for (var t = 0; t < game.turns.length; t++) {
        var ev = game.turns[t].ev;
        for (var i = 0; i < ev.length; i++) {
          var e = ev[i];
          var isOpp = e.s && e.s !== me;
          if (e.t === 'dmg') {
            var toMe = e.to === 'p' + me;
            var toOpp = typeof e.to === 'string' && e.to !== 'p' + me;
            if (isOpp) add(opp, e.g, e.n, 'dmg');
            else if (toOpp || !toMe) add(mine, e.g, e.n, 'dmg');
          } else if (e.t === 'destroy' || e.t === 'exile' || e.t === 'dies' || e.t === 'sacrifice') {
            if (e.by && e.from === 'battlefield') {
              var victimMine = e.s === me;
              if (victimMine && e.bs !== me) add(opp, e.by, 4, 'kills');
              if (!victimMine && e.bs === me) add(mine, e.by, 4, 'kills');
            }
          } else if (e.t === 'counter' && e.by) {
            if (e.bs !== me) add(opp, e.by, 3, 'counters'); else add(mine, e.by, 3, 'counters');
          } else if (e.t === 'cast') {
            if (isOpp) add(opp, e.g, 1, 'casts'); else add(mine, e.g, 1, 'casts');
          } else if (e.t === 'land') {
            if (isOpp) oppLand++; else myLand++;
          }
        }
      }
    }
    function top(bag) {
      var arr = [];
      for (var k in bag) arr.push(bag[k]);
      arr.sort(function (a, b) { return b.pts - a.pts; });
      return arr.slice(0, 3);
    }
    return { turns: turns, oppTop: top(opp), myTop: top(mine), myLands: myLand, oppLands: oppLand };
  }

  /* ------------------------------------------------------------------ колоды */

  /**
   * Разбор списка колоды в формате экспорта MTGA:
   *   Deck / Sideboard / Commander / Companion
   *   4 Lightning Bolt (STA) 42
   * Возвращает [{section, n, name, set, num}].
   */
  function parseDeck(text) {
    var out = [];
    var section = 'Deck';
    var lines = String(text || '').split(/\r?\n/);
    for (var i = 0; i < lines.length; i++) {
      var s = lines[i].trim();
      if (!s) { if (out.length && section === 'Deck') section = 'Sideboard'; continue; }
      var low = s.toLowerCase();
      if (/^(deck|колода|main|мейн)$/.test(low)) { section = 'Deck'; continue; }
      if (/^(sideboard|сайдборд|сайд)$/.test(low)) { section = 'Sideboard'; continue; }
      if (/^(commander|командир)$/.test(low)) { section = 'Commander'; continue; }
      if (/^(companion|компаньон)$/.test(low)) { section = 'Companion'; continue; }
      if (/^about$/.test(low) || /^name\s/.test(low)) continue;
      var m = s.match(/^(\d+)\s*x?\s+(.+?)(?:\s+\(([A-Za-z0-9_]{2,6})\)(?:\s+(\S+))?)?\s*$/);
      if (!m) continue;
      out.push({ section: section, n: +m[1], name: m[2].trim(), set: m[3] || '', num: m[4] || '' });
    }
    return out;
  }

  /** Обратно в текст. names: функция имя→имя (перевод) или null. withSet: оставить (SET) N. */
  function formatDeck(items, names, withSet) {
    var by = {}, order = [];
    for (var i = 0; i < items.length; i++) {
      var it = items[i];
      if (!by[it.section]) { by[it.section] = []; order.push(it.section); }
      by[it.section].push(it);
    }
    var ruTitle = { Deck: 'Колода', Sideboard: 'Сайдборд', Commander: 'Командир', Companion: 'Компаньон' };
    var parts = [];
    for (var j = 0; j < order.length; j++) {
      var sec = order[j];
      var lines = [withSet ? sec : (ruTitle[sec] || sec)];
      for (var k = 0; k < by[sec].length; k++) {
        var x = by[sec][k];
        var nm = names ? names(x.name) : x.name;
        var line = x.n + ' ' + nm;
        if (withSet && x.set) line += ' (' + x.set + ')' + (x.num ? ' ' + x.num : '');
        lines.push(line);
      }
      parts.push(lines.join('\n'));
    }
    return parts.join('\n\n');
  }

  var api = {
    Scanner: Scanner, Parser: Parser, exportMatch: exportMatch, summarize: summarize,
    parseDeck: parseDeck, formatDeck: formatDeck, parseTs: parseTs, MARKERS: MARKERS
  };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.MatchLog = api;
})(typeof window !== 'undefined' ? window : this);
