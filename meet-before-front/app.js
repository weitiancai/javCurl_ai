/* 佳片有约 · 影片管理前端（无第三方依赖，纯静态） */
(function () {
  'use strict';

  // ==================== 配置 ====================
  // 默认走同源相对路径（由 nginx 反向代理）：
  //   /api/authenticate      -> 旧服务 8081（JWT 登录）
  //   /api/crawler/menu*     -> 新服务 8083（增删改查）
  // 本地调试可覆盖：index.html?auth=http://IP:8081&api=http://IP:8083
  var qs = new URLSearchParams(location.search);
  var AUTH_BASE = (qs.get('auth') || '').replace(/\/$/, '');
  var API_BASE = (qs.get('api') || '').replace(/\/$/, '');

  var TOKEN_KEY = 'mb_token';
  var USER_KEY = 'mb_user';

  // ==================== 状态 ====================
  var state = {
    page: 1,
    pageSize: 10,
    title: '',
    total: 0,
    pages: 0
  };

  // ==================== 工具 ====================
  function $(id) { return document.getElementById(id); }

  function token() { return localStorage.getItem(TOKEN_KEY) || ''; }
  function setToken(t, user) {
    if (t) {
      localStorage.setItem(TOKEN_KEY, t);
      localStorage.setItem(USER_KEY, user || '');
    } else {
      localStorage.removeItem(TOKEN_KEY);
      localStorage.removeItem(USER_KEY);
    }
  }

  var toastTimer = null;
  function toast(msg, isError) {
    var el = $('toast');
    el.textContent = msg;
    el.className = 'toast' + (isError ? ' error' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.className = 'toast hidden'; }, 2500);
  }

  function escapeHtml(s) {
    if (s === null || s === undefined) { return ''; }
    return String(s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function authHeaders(extra) {
    var h = extra || {};
    var t = token();
    if (t) { h['Authorization'] = 'Bearer ' + t; }
    return h;
  }

  // 统一请求：401 自动退回登录页
  function request(url, options) {
    options = options || {};
    options.headers = authHeaders(options.headers);
    return fetch(url, options).then(function (resp) {
      if (resp.status === 401) {
        setToken(null);
        showLogin();
        throw new Error('登录已过期，请重新登录');
      }
      return resp.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!resp.ok) {
          var msg = (data && (data.error || data.message)) || ('请求失败（HTTP ' + resp.status + '）');
          throw new Error(msg);
        }
        return data;
      });
    });
  }

  // ==================== 视图切换 ====================
  function showLogin() {
    $('app-view').classList.add('hidden');
    $('login-view').classList.remove('hidden');
    $('login-password').value = '';
    $('login-error').textContent = '';
  }

  function showApp() {
    $('login-view').classList.add('hidden');
    $('app-view').classList.remove('hidden');
    $('current-user').textContent = '当前用户：' + (localStorage.getItem(USER_KEY) || '未知');
    loadPage(1);
  }

  // ==================== 登录 ====================
  function doLogin(evt) {
    evt.preventDefault();
    $('login-error').textContent = '';
    var username = $('login-username').value.trim();
    var password = $('login-password').value;
    var rememberMe = $('login-remember').checked;
    if (!username || !password) {
      $('login-error').textContent = '请输入用户名和密码';
      return;
    }
    fetch(AUTH_BASE + '/api/authenticate', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: username, password: password, rememberMe: rememberMe })
    }).then(function (resp) {
      return resp.text().then(function (text) {
        var data = null;
        try { data = JSON.parse(text); } catch (e) { data = null; }
        if (!resp.ok || !data) {
          var msg = '登录失败';
          if (resp.status === 401) { msg = '用户名或密码错误'; }
          else if (data && data.message) { msg = data.message; }
          else if (text) { msg = text.substring(0, 120); }
          throw new Error(msg);
        }
        // 旧服务返回 id_token（snake_case），兼容 idToken
        var tk = data.id_token || data.idToken || data.token;
        if (!tk) { throw new Error('登录响应中没有 token'); }
        setToken(tk, username);
        showApp();
        toast('登录成功');
      });
    }).catch(function (err) {
      $('login-error').textContent = err.message || '登录失败';
    });
  }

  function logout() {
    setToken(null);
    showLogin();
  }

  // ==================== 列表 ====================
  function loadPage(page) {
    state.page = page;
    var url = API_BASE + '/api/crawler/menu/page?page=' + page
      + '&pageSize=' + state.pageSize
      + '&title=' + encodeURIComponent(state.title);

    return request(url).then(function (data) {
      state.total = data.total || 0;
      state.pages = data.pages || 0;
      renderTable(data.records || []);
      renderPager();
    }).catch(function (err) {
      toast(err.message, true);
    });
  }

  function renderTable(records) {
    var tbody = $('menu-tbody');
    if (!records.length) {
      tbody.innerHTML = '';
      $('empty-tip').classList.remove('hidden');
      return;
    }
    $('empty-tip').classList.add('hidden');

    tbody.innerHTML = records.map(function (r) {
      return '<tr>'
        + '<td>' + escapeHtml(r.id) + '</td>'
        + '<td class="title" title="' + escapeHtml(r.title) + '">' + escapeHtml(r.title) + '</td>'
        + '<td class="code">' + escapeHtml(r.codeNorm) + '</td>'
        + '<td>' + escapeHtml(r.size) + '</td>'
        + '<td>' + escapeHtml(r.time) + '</td>'
        + '<td class="path" title="' + escapeHtml(r.path) + '">' + escapeHtml(r.path) + '</td>'
        + '<td>' + escapeHtml(r.tag) + '</td>'
        + '<td class="ops">'
        + '<button class="ghost" data-op="edit" data-id="' + escapeHtml(r.id) + '">编辑</button>'
        + '<button class="danger" data-op="delete" data-id="' + escapeHtml(r.id) + '">删除</button>'
        + '</td>'
        + '</tr>';
    }).join('');
  }

  function renderPager() {
    $('page-info').textContent = '第 ' + state.page + ' / ' + Math.max(state.pages, 1) + ' 页';
    $('total-info').textContent = '共 ' + state.total + ' 条';
    $('prev-btn').disabled = state.page <= 1;
    $('next-btn').disabled = state.page >= state.pages;
  }

  // ==================== 新增 / 编辑 ====================
  function openModal(record) {
    $('form-error').textContent = '';
    if (record) {
      $('modal-title').textContent = '编辑影片（ID ' + record.id + '）';
      $('form-id').value = record.id;
      $('form-title').value = record.title || '';
      $('form-size').value = record.size || '';
      $('form-time').value = record.time || '';
      $('form-path').value = record.path || '';
      $('form-tag').value = record.tag || '';
      $('form-fsize').value = record.fSize === null || record.fSize === undefined ? '' : record.fSize;
    } else {
      $('modal-title').textContent = '新增影片';
      $('form-id').value = '';
      $('menu-form').reset();
    }
    $('modal').classList.remove('hidden');
    $('form-title').focus();
  }

  function closeModal() {
    $('modal').classList.add('hidden');
  }

  function currentRecordsCache() { return state._records || []; }

  function submitForm(evt) {
    evt.preventDefault();
    $('form-error').textContent = '';

    var id = $('form-id').value.trim();
    var body = {
      title: $('form-title').value.trim(),
      size: $('form-size').value.trim(),
      time: $('form-time').value.trim(),
      path: $('form-path').value.trim(),
      tag: $('form-tag').value.trim()
    };
    var fsize = $('form-fsize').value.trim();
    if (fsize) { body.fSize = Number(fsize); }
    if (!body.title) {
      $('form-error').textContent = '标题不能为空';
      return;
    }

    var url = API_BASE + '/api/crawler/menu';
    var method = id ? 'PUT' : 'POST';
    if (id) { body.id = Number(id); }

    request(url, {
      method: method,
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    }).then(function () {
      closeModal();
      toast(id ? '修改成功' : '新增成功');
      loadPage(id ? state.page : 1);
    }).catch(function (err) {
      $('form-error').textContent = err.message;
    });
  }

  function deleteRecord(id) {
    if (!window.confirm('确定删除 ID=' + id + ' 的记录吗？此操作不可恢复。')) { return; }
    request(API_BASE + '/api/crawler/menu?id=' + encodeURIComponent(id), { method: 'DELETE' })
      .then(function () {
        toast('删除成功');
        var next = state.page;
        if (state.total - 1 <= (state.page - 1) * state.pageSize && state.page > 1) { next = state.page - 1; }
        loadPage(next);
      })
      .catch(function (err) { toast(err.message, true); });
  }

  // ==================== 事件绑定 ====================
  function bind() {
    $('login-form').addEventListener('submit', doLogin);
    $('logout-btn').addEventListener('click', logout);

    $('search-btn').addEventListener('click', function () {
      state.title = $('search-title').value.trim();
      loadPage(1);
    });
    $('search-title').addEventListener('keydown', function (e) {
      if (e.key === 'Enter') {
        state.title = $('search-title').value.trim();
        loadPage(1);
      }
    });
    $('reset-btn').addEventListener('click', function () {
      $('search-title').value = '';
      state.title = '';
      loadPage(1);
    });
    $('page-size').addEventListener('change', function () {
      state.pageSize = Number($('page-size').value) || 10;
      loadPage(1);
    });

    $('prev-btn').addEventListener('click', function () {
      if (state.page > 1) { loadPage(state.page - 1); }
    });
    $('next-btn').addEventListener('click', function () {
      if (state.page < state.pages) { loadPage(state.page + 1); }
    });

    $('add-btn').addEventListener('click', function () { openModal(null); });
    $('cancel-btn').addEventListener('click', closeModal);
    $('menu-form').addEventListener('submit', submitForm);
    $('modal').addEventListener('click', function (e) {
      if (e.target === $('modal')) { closeModal(); }
    });

    // 表格内操作按钮（事件委托）
    $('menu-tbody').addEventListener('click', function (e) {
      var btn = e.target.closest('button[data-op]');
      if (!btn) { return; }
      var id = btn.getAttribute('data-id');
      var op = btn.getAttribute('data-op');
      if (op === 'delete') {
        deleteRecord(id);
        return;
      }
      // 编辑：重新拉这一页数据，找到对应记录
      var url = API_BASE + '/api/crawler/menu/page?page=' + state.page
        + '&pageSize=' + state.pageSize + '&title=' + encodeURIComponent(state.title);
      request(url).then(function (data) {
        var rec = (data.records || []).find(function (r) { return String(r.id) === String(id); });
        if (rec) { openModal(rec); } else { toast('未找到该记录，请刷新后重试', true); }
      }).catch(function (err) { toast(err.message, true); });
    });
  }

  // ==================== 启动 ====================
  document.addEventListener('DOMContentLoaded', function () {
    bind();
    if (token()) {
      showApp();
    } else {
      showLogin();
    }
  });
})();
