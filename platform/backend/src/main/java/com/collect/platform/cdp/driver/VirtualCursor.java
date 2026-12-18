package com.collect.platform.cdp.driver;

/**
 * 页面内虚拟光标：在抖音页面里画一个跟随鼠标事件的圆点光标（纯可视化，不改变任何输入行为）。
 *
 * <p>只在 douyin.com 页面生效，其他页面注入脚本后直接跳过不显示；光标 4 秒没有移动自动淡出。
 * 监听的是页面收到的 mousemove（CDP Input.dispatchMouseEvent 派发的可信事件），
 * 所以拟人轨迹移动、点击前移动、滚动前移动都会带着它走。</p>
 */
public final class VirtualCursor {

    private VirtualCursor() {
    }

    public static final String SCRIPT = """
            (()=>{try{
              if(window.__dyaCursorInstalled)return 'ok';
              if(!/(^|\\.)douyin\\.com$/.test(location.hostname))return 'skip';
              window.__dyaCursorInstalled=true;
              var ensure=function(){
                if(!document.body)return null;
                var el=document.getElementById('__dya_cursor');
                if(el)return el;
                el=document.createElement('div');
                el.id='__dya_cursor';
                el.style.cssText='position:fixed;left:-100px;top:-100px;width:18px;height:18px;margin:-9px 0 0 -9px;'
                  +'border-radius:50%;border:1.5px solid rgba(255,255,255,.95);background:rgba(0,0,0,.35);'
                  +'box-shadow:0 0 4px rgba(0,0,0,.5);pointer-events:none;z-index:2147483647;opacity:0;'
                  +'transition:opacity .25s ease;';
                document.body.appendChild(el);
                return el;
              };
              var hideTimer=0;
              var move=function(e){
                var el=ensure();
                if(!el)return;
                el.style.left=e.clientX+'px';
                el.style.top=e.clientY+'px';
                el.style.opacity='1';
                clearTimeout(hideTimer);
                hideTimer=setTimeout(function(){el.style.opacity='0';},4000);
              };
              window.addEventListener('mousemove',move,{capture:true,passive:true});
              window.addEventListener('mousedown',move,{capture:true,passive:true});
              return 'ok';
            }catch(e){return 'err'}})()
            """;
}
