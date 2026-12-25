/* KoeDL Android: ajustes que complementam o CSS (roda por ultimo, so no app Android). */
(function(){
  var b=document.body;if(!b)return;
  b.classList.add('android');

  function fix(){
    /* tira as abas do cabecalho: presas na parte de baixo da tela (o cabecalho tem filtro de fundo, que prenderia o position:fixed nele) */
    var nav=document.querySelector('.tabs');
    if(nav&&nav.parentNode!==b)b.appendChild(nav);
    /* detalhes/log entram na area de rolagem (nao ficam presos embaixo da barra) */
    var dt=document.getElementById('dt'),mn=document.getElementById('main');
    if(dt&&mn&&dt.parentNode!==mn)mn.appendChild(dt);
    /* controles de ponteiro nao se aplicam a tela de toque */
    var cm=document.getElementById('curmode');
    if(cm){var cf=cm.closest('.fld');if(cf)cf.style.display='none'}
    ['curanimrow','cursz','curpick'].forEach(function(id){var e=document.getElementById(id);if(e)e.style.display='none'});
    /* Android usa sempre esta interface: esconde o cartao que troca Clássica/Neon */
    var card=document.getElementById('card_skin');
    if(card&&card.parentNode){card.parentNode.removeChild(card);try{if(typeof cfgNav==='function')cfgNav()}catch(e){}}
    /* aba Converter ganha o icone das abas */
    var tc=document.getElementById('t_conv');
    if(tc&&!tc.classList.contains('ic'))tc.classList.add('ic','ic-refresh');
  }

  function boot(){
    fix();
    try{new MutationObserver(fix).observe(document.body,{childList:true,subtree:true})}catch(e){}
    setTimeout(fix,300);setTimeout(fix,1500);

    /* no Android a atualizacao baixa a APK e abre o instalador; o texto do desktop fala em "reabrir" */
    var u=document.getElementById('updt');
    if(u){
      var sync=function(){
        try{
          if(typeof t!=='function')return;
          var rs=t('upd_restart');
          if(rs&&rs!=='upd_restart'&&u.textContent===rs)u.textContent=t('upd_android');
        }catch(e){}
      };
      try{new MutationObserver(sync).observe(u,{childList:true,characterData:true,subtree:true})}catch(e){}
    }
  }
  if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',boot);else boot();
})();
