/* 车机快捷动作库
 *
 * 加新功能：在 REG 里加一项，页面上放个容器再 ACT.bar('key', '#容器')。
 * 统一 POST /run，带 cmd（CarCmd 语义）+ 老 act/aidl 参数，由后端自动分发
 * （carcmd 在走语义注入，不在回退无障碍/AIDL）。即发即忘，不读响应；
 * 结果由每秒一次的 onData 推送体现，页面自己调 ACT.mark() 高亮。
 */
var ACT = (function () {
  'use strict';

  /* 每项字段：
   *   d     display id，0 = 主屏
   *   act   启动时带的 action，能直接落到目标页（冷启动才生效）
   *   a     启动的组件，空串表示不启动、直接在当前页点
   *   nav   找不到目标时的导航路径（按顺序点这些文字）
   *   opt   按钮文字，按钮组按它生成，顺序必须与设置页一致
   *   aidl  可选：AIDL 名。有它就直写，不走无障碍点 UI
   *   tgt   可选：真实点击目标，与 opt 同序；缺省用 opt 的文字。
   *         @ 开头表示设置页的 view-id：有些设置项的文字不在无障碍树里
   *         （被合并进容器），但 id 一定在
   *   label 按钮组前缀文字
   */
  var REG = {
    wiper: {
      d: 0,
      act: 'com.zone.intent.tab.vehiclesettings',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: ['雨刮后视镜'],
      opt: ['低', '标准', '高', '极高'],
      /* cmd：CarCmd 语义指令，与 opt 一一对应（有 carcmd 时走语义注入） */
      cmd: ['雨刮低', '雨刮标准', '雨刮高', '雨刮极高'],
      tgt: ['@c_tab_indicator_item_text#0', '@c_tab_indicator_item_text#1',
            '@c_tab_indicator_item_text#2', '@c_tab_indicator_item_text#3'],
      label: '雨刮'
    },
    win: {
      d: 0,
      act: 'com.zone.intent.tab.vehiclesettings',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: ['门窗'],
      opt: ['全关', '全开', '通风'],
      cmd: ['关闭所有车窗', '打开所有车窗', '主驾车窗通风'],
      tgt: ['@outer_door_ivi_window_fully_closed',
            '@outer_door_ivi_window_fully_open', '@outer_door_ivi_window_wind'],
      label: '车窗'
    },
    drive: {
      d: 0,
      /* tab.driveexperience 直达「驾驶体验」，不点左侧导航——
         左侧导航是 RecyclerView，滚下去后上方项会被回收出无障碍树 */
      act: 'com.zone.intent.tab.driveexperience',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: [],
      opt: ['单踏板控制'],
      /* 驾驶体验页的 RecyclerView 里只有这一个 item，@item#0 就是它。
         没有 outer_* 那种专属 id，文字也搜不到（节点被合并） */
      tgt: ['@item#0'],
      label: '驾驶'
    },
    light: {
      d: 0,
      /* tab.light 直达「灯光 > 外部车灯」，不用点左侧导航。 */
      act: 'com.zone.intent.tab.light',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: [],
      opt: ['关闭', '示廓', '自动'],
      cmd: ['关闭车灯', '打开示廓灯', '打开自动大灯'],
      /* 车机设置页灯光那一排 4 个位置：text#0=关闭、image#0=示宽(示廓)、image#1=近光、
         text#1=自动（示宽/近光是纯图标没有文字，只能按 image 索引）。
         这里只用三段，示廓取 image#0 那个位置。 */
      tgt: ['@c_tab_indicator_item_text#0', '@c_tab_indicator_item_image#0',
            '@c_tab_indicator_item_text#1'],
      /* 三段：关闭=0 示廓=2 自动=1（近光(3) 归到自动档显示） */
      val: [0, 2, 1],
      label: '车灯'
    },
    /* 后雾灯：和单踏板一样只走无障碍——灯光页的「后雾灯」整行可点，点一下反转 */
    rearfog: {
      d: 0,
      act: 'com.zone.intent.tab.light',
      a: 'com.zone.hmi.settings/.ui.MainFragmentActivity',
      nav: [],
      opt: ['后雾灯'],
      tgt: ['@outer_lights_rear_fog_container'],
      label: '后雾灯'
    },
    /* 键名用 wirelesscharging 不用 charge：车本身还有充电相关功能，charge 会撞语义 */
    /* 只有 aidl 一项：fire() 见到 aidl 就直接写，不再进设置页点 UI，
       所以不需要 act / a / nav / tgt（那些是无障碍那条路的参数） */
    wirelesscharging: {
      opt: ['无线充电'],
      aidl: 'wirelesscharging',
      /* 开关：开/关两条语义指令，按当前 state 选 */
      cmd: ['打开无线充电', '关闭无线充电'],
      label: '无线充电'
    },
    winlock: {
      opt: ['锁车关窗'],
      cmd: ['打开锁车自动关窗', '关闭锁车自动关窗'],
      label: '锁车关窗'
    },
    wheelheat: {
      opt: ['方向盘热'],
      cmd: ['方向盘加热', '关闭方向盘加热'],
      label: '方向盘热'
    },
    driverheat: {
      opt: ['主驾加热'],
      cmd: ['主驾座椅加热', '关闭主驾座椅加热'],
      label: '主驾加热'
    },
    passengerheat: {
      opt: ['副驾加热'],
      cmd: ['副驾座椅加热', '关闭副驾座椅加热'],
      label: '副驾加热'
    },
    ventdriver: {
      opt: ['主驾通风'],
      cmd: ['主驾座椅通风', '关闭主驾座椅通风'],
      label: '主驾通风'
    },
    ventpassenger: {
      opt: ['副驾通风'],
      cmd: ['副驾座椅通风', '关闭副驾座椅通风'],
      label: '副驾通风'
    },
    massdriver: {
      opt: ['主驾按摩'],
      cmd: ['主驾座椅按摩', '关闭主驾座椅按摩'],
      label: '主驾按摩'
    },
    masspassenger: {
      opt: ['副驾按摩'],
      cmd: ['副驾座椅按摩', '关闭副驾座椅按摩'],
      label: '副驾按摩'
    },
    sentinel: {
      opt: ['哨兵模式'],
      cmd: ['打开哨兵模式', '关闭哨兵模式'],
      label: '哨兵模式'
    }
  };

  /** 发起一次动作。key/opt 下标；val=开关目标状态(true开/false关，非开关忽略)。 */
  function fire(key, idx, val) {
    var c = REG[key];
    if (!c) return;
    var parts = [];

    // cmd：双值数组 = 开关，按 val 布尔选 [0]开/[1]关；其余（含两段选择如车灯）按 opt 下标
    if (c.cmd) {
      var cmd;
      if (c.cmd.length === 2 && typeof val === 'boolean') {
        cmd = val ? c.cmd[0] : c.cmd[1];
      } else {
        cmd = (idx >= 0 && idx < c.cmd.length) ? c.cmd[idx] : null;
      }
      if (cmd) parts.push('cmd=' + encodeURIComponent(cmd));
    }

    // 老 act 参数（carcmd 不在时回退用）
    if (c.aidl) {
      parts.push('k=' + encodeURIComponent(c.aidl));
      parts.push('v=' + (val ? 1 : 0));
    } else if (idx >= 0 && idx < c.opt.length) {
      var t = (c.tgt && c.tgt[idx]) || c.opt[idx];
      parts.push('d=' + (c.d || 0));
      parts.push('x=' + encodeURIComponent(c.act || ''));
      parts.push('a=' + encodeURIComponent(c.a || ''));
      parts.push('t=' + encodeURIComponent(t));
      parts.push('nav=' + (c.nav ? c.nav.map(encodeURIComponent).join(',') : ''));
    }

    parts.push('_=' + Date.now());
    /* 走 dash 桥，不依赖 8090 HTTP */
    /* 第二参 quiet：点击卡片要语音反馈，不发提示音 */
    try { return dash.run(parts.join('&'), true); } catch (e) { return null; }
  }

  /** 把按钮组渲染到容器里。容器的样式由页面 CSS 决定。 */
  function bar(key, sel) {
    var c = REG[key], box = document.querySelector(sel);
    if (!c || !box) return;
    var h = '<span>' + (c.label || key) + '</span>';
    for (var i = 0; i < c.opt.length; i++) {
      h += '<button data-k="' + key + '" data-i="' + i + '">' + c.opt[i] + '</button>';
    }
    box.innerHTML = h;
    box.addEventListener('click', function (e) {
      var t = e.target;
      if (t.tagName !== 'BUTTON') return;
      fire(t.getAttribute('data-k'), parseInt(t.getAttribute('data-i'), 10));
      e.preventDefault();
    }, { passive: false });
  }

  /** 高亮当前值。v 是信号值，直接就是 opt 下标。 */
  function mark(key, v, sel) {
    var c = REG[key], box = document.querySelector(sel);
    if (!box) return;
    var n = (v === null || v === undefined) ? -1 : Number(v);
    /* 有 val 表时把信号值换算成按钮下标（信号值顺序不一定等于按钮顺序） */
    if (c && c.val) n = c.val.indexOf(n);
    var bs = box.querySelectorAll('button');
    for (var i = 0; i < bs.length; i++) {
      bs[i].className = (i === n) ? 'on' : '';
    }
  }

  /** 单独设置某个按钮的选中态，不动同组其他按钮。
   *  用于开关类按钮（只有开/关），区别于 mark() 的多选一。 */
  function one(key, idx, v, sel) {
    var box = document.querySelector(sel);
    if (!box) return;
    var b = box.querySelector('button[data-k="' + key + '"][data-i="' + idx + '"]');
    if (b) b.className = v ? 'on' : '';
  }

  return { fire: fire, bar: bar, mark: mark, one: one, reg: REG };
})();
