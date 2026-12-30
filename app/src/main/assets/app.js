
const SUMMARY_LAST_KEY = 'velora_last_summary_track';
let lastOpenedSource = 'libraryScreen';
try { lastOpenedSource = localStorage.getItem('velora_last_source') || 'libraryScreen'; } catch (_) {}
function setOpenedSource(screenId) {
  lastOpenedSource = screenId;
  try { localStorage.setItem('velora_last_source', screenId); } catch (_) {}
}
function saveLastSummaryTrack(track) {
  if (!track) return;
  try { localStorage.setItem(SUMMARY_LAST_KEY, JSON.stringify(track)); } catch (_) {}
}
function getLastSummaryTrack() {
  try { return JSON.parse(localStorage.getItem(SUMMARY_LAST_KEY) || 'null'); } catch (_) { return null; }
}

(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const state = {
    tracks: [], trash: [], currentUri: null, positionMs: 0, durationMs: 0,
    playing: false, ready: false, speed: 1, pitch: 1, repeatOne: false,
    summaryLastUri: null, summaryPositionMs: 0,
    muted: false, skipSeconds: 20, sleepEndAt: 0, artwork: null,
    filter: 'all', folderPath: null, lastTrackUri: null, screen: 'libraryScreen', sort: 'newest', search: '', renderedArtwork: undefined,
    renameUri: null, pendingConfirm: null, lastToastTimer: null, lastQueue: [], returnScreen: 'libraryScreen'
  };

  const bridge = (name, ...args) => {
    try {
      if (window.Velora && typeof window.Velora[name] === 'function') return window.Velora[name](...args);
      toast('هذه الوظيفة متاحة داخل تطبيق Android فقط.');
    } catch (error) { toast('تعذر تنفيذ العملية: ' + (error?.message || 'خطأ')); }
  };
  const safeText = (value) => String(value ?? '');
  const escapeHtml = (value) => safeText(value).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const fmtTime = (ms) => {
    const total = Math.max(0, Math.floor((Number(ms) || 0) / 1000));
    const h = Math.floor(total / 3600), m = Math.floor(total % 3600 / 60), s = total % 60;
    return [h,m,s].map(n => String(n).padStart(2,'0')).join(':');
  };
  const fmtSize = (bytes) => {
    const n = Number(bytes) || 0;
    if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  };
  const toast = (message) => {
    const el = $('toast');
    if (!el) return;
    el.textContent = safeText(message);
    el.classList.add('visible');
    clearTimeout(state.lastToastTimer);
    state.lastToastTimer = setTimeout(() => el.classList.remove('visible'), 2600);
  };
  const show = (id, yes) => $(id)?.classList.toggle('hidden', !yes);
  const currentTrack = () => state.tracks.find(t => t.uri === state.currentUri) || state.trash.find(t => t.uri === state.currentUri) || null;
  const byteSort = (a,b) => (a.title || '').localeCompare(b.title || '', 'ar', {sensitivity:'base'});
  function sortedTracks() {
    let list = state.tracks.filter(t => (state.filter !== 'favorites' || t.favorite) && (!state.folderPath || String(t.relativePath || '') === state.folderPath));
    if (state.search.trim()) list = list.filter(t => (t.title || '').toLocaleLowerCase().includes(state.search.trim().toLocaleLowerCase()));
    const date = key => Number(key) || 0;
    switch (state.sort) {
      case 'oldest': list.sort((a,b)=>date(a.dateAddedSec)-date(b.dateAddedSec)); break;
      case 'modifiedNew': list.sort((a,b)=>date(b.dateModifiedSec)-date(a.dateModifiedSec)); break;
      case 'modifiedOld': list.sort((a,b)=>date(a.dateModifiedSec)-date(b.dateModifiedSec)); break;
      case 'metadataNew': list.sort((a,b)=>date(b.metadataDateMs || b.dateAddedSec*1000)-date(a.metadataDateMs || a.dateAddedSec*1000)); break;
      case 'metadataOld': list.sort((a,b)=>date(a.metadataDateMs || a.dateAddedSec*1000)-date(b.metadataDateMs || b.dateAddedSec*1000)); break;
      case 'downloads': list.sort((a,b)=>Number(String(b.relativePath||'').toLowerCase().includes('download'))-Number(String(a.relativePath||'').toLowerCase().includes('download')) || date(b.dateAddedSec)-date(a.dateAddedSec)); break;
      case 'nameAsc': list.sort(byteSort); break;
      case 'nameDesc': list.sort((a,b)=>byteSort(b,a)); break;
      case 'longest': list.sort((a,b)=>date(b.durationMs)-date(a.durationMs)); break;
      case 'shortest': list.sort((a,b)=>date(a.durationMs)-date(b.durationMs)); break;
      case 'biggest': list.sort((a,b)=>date(b.sizeBytes)-date(a.sizeBytes)); break;
      default: list.sort((a,b)=>date(b.dateAddedSec)-date(a.dateAddedSec));
    }
    return list;
  }
  function summaryTracks() {
    return state.tracks.filter(t => Number(t.durationMs) >= 2400000);
  }
  function renderSummary() {
    const list = summaryTracks();
    $('summaryList').replaceChildren();
    $('summaryCount').textContent = String(list.length);
    $('summaryEmpty').classList.toggle('hidden', list.length !== 0);
    list.forEach(track => $('summaryList').appendChild(makeTrackRow(track, false, true)));
    const last = state.tracks.find(t => t.uri === state.summaryLastUri);
    $('summaryResumeBtn').disabled = !last;
    $('summaryResumeTitle').textContent = last
      ? last.title + ' · ' + fmtTime(state.summaryPositionMs)
      : 'لم يتم تشغيل ملخص بعد';
  }

  function renderLastResume() {
    const track = state.tracks.find(t => t.uri === state.lastTrackUri);
    show('resumeLastTrackBar', !!track);
    if (track) $('resumeLastTrackBtn').textContent = 'متابعة آخر مقطع · ' + track.title;
  }

  function renderFolders() {
    const root = $('foldersList');
    root.replaceChildren();
    const groups = new Map();
    state.tracks.forEach(t => {
      const path = String(t.relativePath || 'بدون مجلد');
      if (!groups.has(path)) groups.set(path, []);
      groups.get(path).push(t);
    });
    groups.forEach((items, path) => {
      const b = document.createElement('button');
      b.className = 'audio-row folder-entry';
      const name = String(path).split(/[\\/]/).filter(Boolean).pop() || 'مجلد';
      b.textContent = '▣  ' + name + ' · ' + items.length + ' ملف';
      b.addEventListener('click', () => {
        state.folderPath = path;
        state.filter = 'all';
        document.querySelectorAll('.tab').forEach(t => t.classList.toggle('active', t.dataset.filter === 'all'));
        renderLibrary();
        renderScreen('libraryScreen');
      });
      root.appendChild(b);
    });
  }

  function renderLibrary() {
    const list = sortedTracks();
    $('audioList').replaceChildren();
    $('libraryCount').textContent = `${state.tracks.length} مقطع صوتي على الهاتف`;
    $('visibleCount').textContent = `${list.length} ملف`;
    $('allCount').textContent = state.tracks.length;
    $('favoriteCount').textContent = state.tracks.filter(t=>t.favorite).length;
    $('sortSelect').value = state.sort;
    $('searchInput').value = state.search;
    $('clearSearch').classList.toggle('hidden', !state.search);
    $('emptyState').classList.toggle('hidden', list.length !== 0);
    list.forEach(track => $('audioList').appendChild(makeTrackRow(track, false)));
    renderSummary();
    renderFavoriteAction();
    renderMiniPlayer();
    renderLastResume();
  }
  function makeTrackRow(track, isTrash, isSummary = false) {
    const row = document.createElement('article');
    row.className = 'audio-row' + (track.uri === state.currentUri ? ' current' : '');
    const icon = document.createElement('div'); icon.className='track-icon'; icon.textContent='♫';
    const info = document.createElement('div'); info.className='track-info';
    const title = document.createElement('button'); title.className='track-title'; title.textContent=track.title || 'مقطع صوتي';
    title.addEventListener('click', () => isTrash ? bridge('restore', track.uri) : (isSummary ? playSummary(track.uri) : play(track.uri)));
    const meta = document.createElement('div'); meta.className='track-meta-line';
    if (!isTrash && Number(track.lastPositionMs)>500) {
      const resume=document.createElement('span'); resume.className='resume-chip'; resume.textContent='متابعة '+fmtTime(track.lastPositionMs); meta.appendChild(resume);
    }
    const duration=document.createElement('span'); duration.textContent=fmtTime(track.durationMs); meta.appendChild(duration);
    const size=document.createElement('span'); size.textContent=fmtSize(track.sizeBytes); meta.appendChild(size);
    info.append(title,meta);
    const menuWrap=document.createElement('div'); menuWrap.className='row-menu-wrap';
    const menuButton=document.createElement('button'); menuButton.className='row-menu-button'; menuButton.textContent='⋮'; menuButton.setAttribute('aria-label','خيارات المقطع');
    const menu=document.createElement('div'); menu.className='row-menu hidden';
    const add=(label,action,danger=false)=>{const b=document.createElement('button');b.textContent=label;if(danger)b.classList.add('danger');b.addEventListener('click',()=>{menu.classList.add('hidden');action();});menu.appendChild(b);};
    if (isTrash) {
      add('استعادة',()=>bridge('restore',track.uri));
      add('حذف نهائي من الهاتف',()=>confirmAction('حذف نهائي','سيطلب Android موافقتك لحذف الملف الأصلي من الجهاز. لا يمكن التراجع بعد الموافقة.',()=>bridge('deletePermanently',track.uri)),true);
    } else {
      add('تشغيل',()=>isSummary ? playSummary(track.uri) : play(track.uri));
      add(track.favorite?'إزالة من المفضلة':'إضافة إلى المفضلة',()=>bridge('toggleFavorite',track.uri));
      add('مشاركة',()=>bridge('share',track.uri));
      add('تعديل الاسم',()=>openRename(track));
      add('حذف إلى السلة',()=>confirmAction('نقل إلى السلة','سيختفي المقطع من المكتبة ويتوقف فوراً إذا كان هو المقطع المشغّل. يمكن استعادته من السلة.',()=>bridge('moveToTrash',track.uri)),true);
    }
    menuButton.addEventListener('click',(event)=>{
      event.preventDefault();
      event.stopPropagation();

      const wasOpen = !menu.classList.contains('hidden');

      document.querySelectorAll('.row-menu').forEach(m=>{
        m.classList.add('hidden');
      });

      if (wasOpen) return;

      const rect = menuButton.getBoundingClientRect();
      const menuWidth = Math.min(190, window.innerWidth - 16);
      const menuHeight = Math.min(menu.scrollHeight || 240, window.innerHeight - 24);

      let left = Math.max(8, Math.min(
        rect.right - menuWidth,
        window.innerWidth - menuWidth - 8
      ));

      let top = rect.bottom + 6;
      if (top + menuHeight > window.innerHeight - 8) {
        top = Math.max(8, rect.top - menuHeight - 6);
      }

      menu.style.position = 'fixed';
      menu.style.left = left + 'px';
      menu.style.right = 'auto';
      menu.style.top = top + 'px';
      menu.style.width = menuWidth + 'px';
      menu.style.maxHeight = Math.max(100, window.innerHeight - top - 8) + 'px';
      menu.style.overflowY = 'auto';
      menu.style.zIndex = '9999';

      menu.classList.remove('hidden');
    });
    menuWrap.append(menuButton,menu);
    row.append(icon,info,menuWrap);
    return row;
  }
  function renderTrash() {
    $('trashList').replaceChildren();
    $('trashCount').textContent=state.trash.length;
    $('trashEmpty').classList.toggle('hidden',state.trash.length!==0);
    state.trash.forEach(item=>$('trashList').appendChild(makeTrackRow(item,true)));
  }
  function renderPlayer() {
    const track=currentTrack();
    $('playerTitle').textContent=track?.title || 'اختر مقطعاً من المكتبة';
    $('playerAlbum').textContent=track ? `${fmtSize(track.sizeBytes)} · ${fmtTime(track.durationMs)}` : 'Velora Player · High Fidelity';
    $('currentTime').textContent=fmtTime(state.positionMs);
    $('durationTime').textContent=fmtTime(state.durationMs || track?.durationMs || 0);
    $('jumpCurrent').textContent=fmtTime(state.positionMs);
    const max=Math.max(1,state.durationMs || track?.durationMs || 1);
    const pct=Math.max(0,Math.min(1000,state.positionMs/max*1000));
    if (!$('seekSlider').matches(':active')) $('seekSlider').value=String(pct);
    $('playPauseBtn').querySelector('.transport-disc').textContent=state.playing?'Ⅱ':'▶';
    $('playPauseLabel').textContent=state.playing?'إيقاف مؤقت':'تشغيل';
    $('repeatBtn').classList.toggle('active',state.repeatOne);
    $('muteBtn').querySelector('span').textContent=state.muted?'◖̸':'◖';
    $('muteBtn').querySelector('small').textContent=state.muted?'إلغاء الكتم':'كتم الصوت';
    $('rewindValue').textContent=state.skipSeconds;
    $('forwardValue').textContent=state.skipSeconds;
    $('waveform').classList.toggle('playing',state.playing);
    if (state.renderedArtwork !== state.artwork) { state.renderedArtwork=state.artwork; if (state.artwork) { $('coverImage').src=state.artwork; show('coverImage',true); show('coverFallback',false); } else { $('coverImage').removeAttribute('src'); show('coverImage',false); show('coverFallback',true); } }
    renderFavoriteAction(); renderMiniPlayer(); renderSleep();
  }
  function renderFavoriteAction() {
    const isFav=!!currentTrack()?.favorite;
    const btn=$('favoriteCurrentBtn');
    if(btn){btn.classList.toggle('active',isFav);btn.querySelector('span').textContent=isFav?'★':'☆';btn.querySelector('small').textContent=isFav?'إزالة من المفضلة':'إضافة للمفضلة';}
  }
  function renderMiniPlayer() {
    const track=currentTrack();
    show('miniPlayer',!!track && state.screen!=='playerScreen');
    if(!track)return;
    $('miniTitle').textContent=track.title;
    $('miniSubtitle').textContent=state.playing?'يعمل الآن · '+fmtTime(state.positionMs):'متابعة من '+fmtTime(state.positionMs);
    const duration=state.durationMs||track.durationMs||1;
    $('miniMeterFill').style.width=Math.min(100,state.positionMs/duration*100)+'%';
    $('miniPlay').textContent=state.playing?'Ⅱ':'▶';
  }
  function renderSleep() {
    const active=state.sleepEndAt>Date.now();
    show('sleepBanner',active);
    if(active){const left=Math.ceil((state.sleepEndAt-Date.now())/1000);$('sleepText').textContent='مؤقت النوم · '+fmtTime(left*1000);}
  }
  function renderScreen(screen) {
    if(screen!=='playerScreen' && state.fullscreen){state.fullscreen=false;bridge('setFullScreen',false);$('fullscreenBtn').classList.remove('active');}
    state.screen=screen;
    document.querySelector('.app-shell')?.classList.toggle('player-open', screen==='playerScreen');
    ['libraryScreen','playerScreen','trashScreen','summaryScreen','foldersScreen'].forEach(id=>$(id).classList.toggle('active',id===screen));
    document.querySelectorAll('.nav-item[data-screen]').forEach(b=>b.classList.toggle('active',b.dataset.screen===screen));
    $('bottomNav').classList.toggle('hidden',screen==='playerScreen' && window.innerHeight<540);
    renderMiniPlayer();
  }
  function play(uri) {
    if (state.screen !== 'playerScreen') state.returnScreen = state.screen;
    const queue=sortedTracks();
    state.lastQueue=queue.map(t=>t.uri);
    bridge('play',uri,JSON.stringify(state.lastQueue));
    renderScreen('playerScreen');
  }
  function playSummary(uri) {
    if (state.screen !== 'playerScreen') state.returnScreen = 'summaryScreen';
    const queue = summaryTracks();
    state.summaryLastUri = uri;
    bridge('playSummary', uri, JSON.stringify(queue.map(t => t.uri)));
    renderScreen('playerScreen');
  }

  function openRename(track) {
    state.renameUri=track.uri; $('renameInput').value=track.title||''; show('renameOverlay',true);
    setTimeout(()=>$('renameInput').focus(),120);
  }
  function confirmAction(title,message,action){state.pendingConfirm=action;$('confirmTitle').textContent=title;$('confirmText').textContent=message;show('confirmOverlay',true);}
  function closeConfirm(){show('confirmOverlay',false);state.pendingConfirm=null;}
  function requestSettings(){show('settingsOverlay',true);syncSettings();}
  function syncSettings(){
    $('speedSlider').value=String(state.speed);$('speedValue').textContent=Number(state.speed).toFixed(2)+'×';
    $('skipInput').value=state.skipSeconds;
    document.querySelectorAll('[data-pitch]').forEach(b=>b.classList.toggle('active',Math.abs(Number(b.dataset.pitch)-state.pitch)<0.001));
  }
  function callNativePosition(position){bridge('seekTo',String(Math.max(0,Math.floor(position))));}

  window.onNativeLibrary = (items) => { state.tracks=Array.isArray(items)?items:[]; renderLibrary(); renderSummary(); renderPlayer(); };
  window.onNativeTrash = (items) => { state.trash=Array.isArray(items)?items:[]; renderTrash(); };
  window.onNativePermission = (info) => {
    const granted=!!info?.audioGranted;
    show('permissionPanel',!granted);
    if(!granted) toast('إذن الصوتيات غير مفعل. يمكنك منحه من إعدادات Android.');
  };
  window.onNativePlayerState = (info) => {
    if(!info)return;
    state.currentUri=info.currentUri||null;state.positionMs=Number(info.positionMs)||0;state.durationMs=Number(info.durationMs)||0;state.lastTrackUri=info.lastTrackUri||state.lastTrackUri;
    state.summaryLastUri=info.summaryLastUri||state.summaryLastUri;state.summaryPositionMs=Number(info.summaryPositionMs)||0;
    state.playing=!!info.playing;state.ready=!!info.ready;state.speed=Number(info.speed)||1;state.pitch=Number(info.pitch)||1;
    state.repeatOne=!!info.repeatOne;state.muted=!!info.muted;state.skipSeconds=Number(info.skipSeconds)||20;
    state.sleepEndAt=Number(info.sleepEndAt)||0;const previousSort=state.sort;state.sort=info.sort||state.sort;if(Object.prototype.hasOwnProperty.call(info,'artwork'))state.artwork=info.artwork||null;
    if(previousSort!==state.sort)renderLibrary();
    renderPlayer();renderLastResume();
  };
  window.onNativeMessage = (message) => { $('duplicatesBtn').textContent='⧉ فحص التطابق'; toast(message); };
  window.onDuplicateProgress = (progress) => { if(progress?.total) $('duplicatesBtn').textContent=`${progress.done}/${progress.total}`; };
  window.veloraBack = () => {
    if(!$('settingsOverlay').classList.contains('hidden')){show('settingsOverlay',false);return true;}
    if(!$('renameOverlay').classList.contains('hidden')){show('renameOverlay',false);return true;}
    if(!$('confirmOverlay').classList.contains('hidden')){closeConfirm();return true;}
    if(state.screen!=='libraryScreen'){
      if(state.fullscreen){state.fullscreen=false;bridge('setFullScreen',false);$('fullscreenBtn').classList.remove('active');}
      const destination = state.screen === 'playerScreen'
        ? (state.returnScreen || 'libraryScreen')
        : 'libraryScreen';
      renderScreen(destination);return true;
    }
    return false;
  };

  $('permissionBtn').addEventListener('click',()=>bridge('requestAudioPermission'));
  $('emptyPermissionBtn').addEventListener('click',()=>bridge('requestAudioPermission'));
  $('refreshBtn').addEventListener('click',()=>bridge('refreshLibrary'));
  $('settingsRefresh').addEventListener('click',()=>{show('settingsOverlay',false);bridge('refreshLibrary');});
  $('settingsPermission').addEventListener('click',()=>bridge('openPermissionSettings'));
  $('searchInput').addEventListener('input',e=>{state.search=e.target.value;renderLibrary();});
  $('clearSearch').addEventListener('click',()=>{state.search='';renderLibrary();$('searchInput').focus();});
  $('sortSelect').addEventListener('change',e=>{state.sort=e.target.value;bridge('setSort',state.sort);renderLibrary();});
  document.querySelectorAll('.tab').forEach(b=>b.addEventListener('click',()=>{state.filter=b.dataset.filter;document.querySelectorAll('.tab').forEach(t=>t.classList.toggle('active',t===b));renderLibrary();}));
  $('duplicatesBtn').addEventListener('click',()=>confirmAction('فحص المكررات الدقيقة','سيقرأ التطبيق الملفات المتساوية في الحجم ويحسِب بصمة SHA-256 كاملة. سينقل النسخ المتطابقة بايتاً ببايت إلى السلة، ولن يحذف شيئاً نهائياً.',()=>{ $('duplicatesBtn').textContent='جارٍ الفحص…';bridge('removeDuplicates');}));
  $('settingsDuplicates').addEventListener('click',()=>{show('settingsOverlay',false);$('duplicatesBtn').click();});
  $('trashBtn').addEventListener('click',()=>renderScreen('trashScreen'));
  $('settingsTrash').addEventListener('click',()=>{show('settingsOverlay',false);renderScreen('trashScreen');});
  $('backFromTrash').addEventListener('click',()=>renderScreen('libraryScreen'));
  $('backFromFolders').addEventListener('click',()=>renderScreen('libraryScreen'));
  $('resumeLastTrackBtn').addEventListener('click',()=>{if(state.lastTrackUri)play(state.lastTrackUri);});
  $('backFromSummary').addEventListener('click',()=>renderScreen('libraryScreen'));
  $('summaryResumeBtn').addEventListener('click',()=>{if(state.summaryLastUri)playSummary(state.summaryLastUri);});
  $('emptyTrashBtn').addEventListener('click',()=>{if(!state.trash.length){toast('السلة فارغة.');return;}confirmAction('إفراغ سلة المهملات','سيطلب Android موافقتك لحذف الملفات الموجودة في السلة نهائياً من الهاتف.',()=>bridge('deleteAllTrash'));});
  $('backToLibrary').addEventListener('click',()=>renderScreen(state.returnScreen || 'libraryScreen'));
  document.querySelectorAll('.nav-item[data-screen]').forEach(b=>b.addEventListener('click',()=>{if(b.dataset.screen==='foldersScreen')renderFolders();renderScreen(b.dataset.screen);}));
  $('navFavorites').addEventListener('click',()=>{
    state.folderPath=null;state.filter='favorites';
    document.querySelectorAll('.tab').forEach(t=>t.classList.toggle('active',t.dataset.filter==='favorites'));
    renderLibrary();
    renderScreen('libraryScreen');
  });
  $('settingsBtn').addEventListener('click',requestSettings);$('playerSettingsBtn').addEventListener('click',requestSettings);$('playerSettingsBottom').addEventListener('click',requestSettings);$('navSettings').addEventListener('click',requestSettings);$('closeSettings').addEventListener('click',()=>show('settingsOverlay',false));
  $('playPauseBtn').addEventListener('click',()=>bridge('togglePlayPause'));
  $('miniPlay').addEventListener('click',()=>bridge('togglePlayPause'));
  $('miniPrevious').addEventListener('click',()=>bridge('previous'));
  $('miniNext').addEventListener('click',()=>bridge('next'));
  $('miniOpen').addEventListener('click',()=>{state.returnScreen=state.screen;renderScreen('playerScreen');});
  $('nextBtn').addEventListener('click',()=>bridge('next'));$('previousBtn').addEventListener('click',()=>bridge('previous'));
  $('rewindBtn').addEventListener('click',()=>bridge('seekBy',String(-state.skipSeconds)));
  $('forwardBtn').addEventListener('click',()=>bridge('seekBy',String(state.skipSeconds)));
  $('repeatBtn').addEventListener('click',()=>bridge('setRepeat',!state.repeatOne));
  $('muteBtn').addEventListener('click',()=>bridge('toggleMute'));
  $('favoriteCurrentBtn').addEventListener('click',()=>{const t=currentTrack();if(t)bridge('toggleFavorite',t.uri);});
  $('seekSlider').addEventListener('change',e=>{const d=state.durationMs||currentTrack()?.durationMs||0;callNativePosition(d*Number(e.target.value)/1000);});
  $('timeJumpToggle').addEventListener('click',()=>show('timeJumpPanel',$('timeJumpPanel').classList.contains('hidden')));
  $('jumpGo').addEventListener('click',()=>{
    const h=Math.max(0,Number($('jumpHours').value)||0),m=Number($('jumpMinutes').value),s=Number($('jumpSeconds').value);
    if(!Number.isFinite(h)||h<0||h>999||m<0||m>59||s<0||s>59){toast('الساعة بين 0 و999، والدقائق والثواني بين 0 و59.');return;}
    const target=(h*3600+m*60+s)*1000;const duration=state.durationMs||currentTrack()?.durationMs||0;
    if(duration>0&&target>duration){toast('الموضع يتجاوز مدة المقطع.');return;}
    callNativePosition(target);show('timeJumpPanel',false);
  });
  $('coverCard').addEventListener('click',e=>{
    if(e.target.closest('.cover-actions')) return;
    bridge('selectArtwork');
  });
  $('coverEditBtn').addEventListener('click',e=>{
    e.stopPropagation();
    bridge('selectArtwork');
  });
  $('coverRemoveBtn').addEventListener('click',e=>{
    e.stopPropagation();
    confirmAction('إزالة الغلاف','سيعود المشغل إلى الغلاف الافتراضي.',()=>bridge('clearArtwork'));
  });
  $('fullscreenBtn').addEventListener('click',()=>{state.fullscreen=!state.fullscreen;bridge('setFullScreen',state.fullscreen);$('fullscreenBtn').classList.toggle('active',state.fullscreen);});
  $('speedSlider').addEventListener('input',e=>{$('speedValue').textContent=Number(e.target.value).toFixed(2)+'×';});
  $('speedSlider').addEventListener('change',e=>bridge('setSpeed',String(Number(e.target.value))));
  $('resetSpeed').addEventListener('click',()=>{bridge('setSpeed','1');state.speed=1;syncSettings();});
  document.querySelectorAll('[data-pitch]').forEach(b=>b.addEventListener('click',()=>{bridge('setPitch',b.dataset.pitch);state.pitch=Number(b.dataset.pitch);syncSettings();}));
  $('resetPitch').addEventListener('click',()=>{bridge('setPitch','1');state.pitch=1;syncSettings();});
  $('saveSkip').addEventListener('click',()=>{const value=Math.floor(Number($('skipInput').value));if(!Number.isFinite(value)||value<1||value>86400){toast('أدخل قيمة من 1 إلى 86400 ثانية.');return;}bridge('setSkipSeconds',String(value));state.skipSeconds=value;renderPlayer();toast('تم حفظ مدة التقديم والرجوع.');});
  document.querySelectorAll('[data-skip]').forEach(b=>b.addEventListener('click',()=>{$('skipInput').value=b.dataset.skip;}));
  $('startSleep').addEventListener('click',()=>{const value=Math.floor(Number($('sleepMinutes').value));if(value<1||value>1440){toast('أدخل مدة من دقيقة إلى 1440 دقيقة.');return;}bridge('setSleepTimer',String(value));});
  $('stopSleep').addEventListener('click',()=>bridge('cancelSleepTimer'));$('sleepBtn').addEventListener('click',requestSettings);$('cancelSleepBtn').addEventListener('click',()=>bridge('cancelSleepTimer'));
  $('renameCancel').addEventListener('click',()=>show('renameOverlay',false));
  $('renameSave').addEventListener('click',()=>{const title=$('renameInput').value.trim();if(!title){toast('اكتب اسماً صالحاً.');return;}bridge('rename',state.renameUri,title);show('renameOverlay',false);});
  $('confirmCancel').addEventListener('click',closeConfirm);$('confirmOk').addEventListener('click',()=>{const action=state.pendingConfirm;closeConfirm();if(action)action();});
  document.addEventListener('click',e=>{if(!e.target.closest('.row-menu-wrap'))document.querySelectorAll('.row-menu').forEach(m=>m.classList.add('hidden'));});
  document.addEventListener('visibilitychange',()=>{/* Android lifecycle sends a fresh player snapshot when the app resumes. */});
  window.addEventListener('resize',()=>renderMiniPlayer());
  setInterval(renderSleep,1000);
  // اجعل كل مجموعة إعدادات قابلة للطي، ومغلقة افتراضياً.
  document.querySelectorAll('#settingsOverlay .setting-card').forEach(card=>{
    if(card.tagName==='DETAILS') return;
    const heading=card.querySelector(':scope > h3, :scope > .setting-line');
    if(!heading) return;
    const details=document.createElement('details');
    details.className='setting-card';
    const summary=document.createElement('summary');
    summary.className='setting-summary';
    summary.appendChild(heading);
    details.appendChild(summary);
    while(card.firstChild) details.appendChild(card.firstChild);
    card.replaceWith(details);
  });

  window.addEventListener('error', e => {
    const el = document.getElementById('toast');
    if (el) {
      el.textContent = 'خطأ في تشغيل الواجهة: ' + (e.message || 'JavaScript');
      el.classList.add('visible');
    }
  });

  window.addEventListener('unhandledrejection', e => {
    const el = document.getElementById('toast');
    if (el) {
      el.textContent = 'تعذر إكمال عملية في الواجهة.';
      el.classList.add('visible');
    }
  });

  try { renderLibrary(); } catch(e) { console.error('renderLibrary:', e); }
  try { renderSummary(); } catch(e) { console.error('renderSummary:', e); }
  try { renderTrash(); } catch(e) { console.error('renderTrash:', e); }
  try { renderPlayer(); } catch(e) { console.error('renderPlayer:', e); }
})();


document.addEventListener('click', (ev) => {
  const row = ev.target.closest('#summaryList [data-uri], #summaryList .track-row, #summaryScreen [data-uri], #summaryScreen .track-row');
  if (row) {
    const uri = row.dataset.uri || row.dataset.url || '';
    const title = (row.querySelector('.track-title, b, strong')?.textContent || 'آخر ملخص').trim();
    try { localStorage.setItem('velora_last_source', 'summaryScreen'); } catch (_) {}
    if (uri) { try { localStorage.setItem('velora_last_summary_track', JSON.stringify({ uri, title })); } catch (_) {} }
  }
  const backBtn = ev.target.closest('#backFromPlayer, #backToLibrary, .back-btn');
  if (backBtn && localStorage.getItem('velora_last_source') === 'summaryScreen' && backBtn.id !== 'backFromSummary') {
    ev.preventDefault();
    ev.stopImmediatePropagation();
    localStorage.setItem('velora_last_source', 'libraryScreen');
    window.veloraBack?.();
  }
}, true);
