"""Run real Lua diagnostic modules with fake transport/drawing; native drawing stays watched."""

from pathlib import Path

import pytest
from lupa.lua51 import LuaRuntime

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "mods/AKRDevTools/42/media/lua"


@pytest.fixture
def vm():
    lua = LuaRuntime(unpack_returned_tuples=True)
    lua.execute("""
        handlers={};sent={};now=1000;draws={};texts={};panels=0
        package.preload['AKRCore/Core']=function() return {
          instance=function() return {dispatch={}} end,
          Dispatch={on=function(_,event,key,fn) handlers[event..':'..key]=fn end}}
        end
        UIFont={Small=1}
        p={access='admin',getAccessLevel=function(self)return self.access end,
           getUsername=function()return 'akr' end,getPlayerNum=function()return 0 end,
           getZ=function()return 0 end}
        function getSpecificPlayer()return p end
        function getTimestampMs()return now end
        function getServerName()return 'AKR_DayOne_Test_debug' end
        function sendClientCommand(player,module,command,args)sent[#sent+1]={module=module,command=command,args=args} end
        function sendServerCommand(player,module,command,args)sent[#sent+1]={player=player,module=module,command=command,args=args} end
        function getCore()return {getScreenWidth=function()return 1280 end,getScreenHeight=function()return 720 end}end
        function getPlayerByOnlineID(id)return {getX=function()return 10 end,getY=function()return 10 end,getZ=function()return 0 end}end
        zoom=1
        function isoToScreenX(n,x,y,z)return 300+(x-y)*32/zoom end
        function isoToScreenY(n,x,y,z)return 100+(x+y)*16/zoom-z*96 end
        UI={}
        function UI:derive()local c={};c.__index=c;setmetatable(c,{__index=self});return c end
        function UI:new(x,y,w,h)local o={width=w,height=h};setmetatable(o,{__index=self});return o end
        function UI:initialise()if self.createChildren then self:createChildren()end end
        function UI:createChildren()end
        function UI:prerender()end
        function UI:setWidth(w)self.width=w end
        function UI:setHeight(h)self.height=h end
        function UI:setVisible(v)self.visible=v end
        function UI:setWantMouseEvents(v)self.mouse=v end
        function UI:setWantKeyEvents(v)self.keys=v end
        function UI:setTitle(v)self.title=v end
        function UI:setEnable(v)self.enabled=v end
        function UI:addChild(c)end
        function UI:addToUIManager()panels=panels+1 end
        function UI:backMost()end
        function UI:drawLine(tex,x,y,x2,y2,width,a,r,g,b)draws[#draws+1]={x=x,y=y,a=a,r=r,g=g,b=b}end
        function UI:drawText(t,x,y,r,g,b,a,font)texts[#texts+1]=t end
        for _,name in ipairs({'ISPanel','ISCollapsableWindow','ISButton'})do
          _G[name]=UI:derive();package.preload['ISUI/'..name]=function()return _G[name]end
        end
        function snapshot(sequence,action,detail)
          local route={{x=10,y=10,z=0},{x=11,y=10,z=0},{x=12,y=10,z=0}}
          local row={actor=4096,generation=1,id='Mara',state='WALK',action=action or 'out',goal='routine',
            reason='',buffered=2,completed=0,depth=3,hits=0,discards=0,edge=1,cursor=1,source='fallback',
            actions={{kind='WALK',id='out'}},future={}}
          for i=1,3 do row.future[i]={index=i,action='next'..i,status='ready',route=route}end
          if detail~=false then row.route=route end
          return {version=1,epoch='e',sequence=sequence,detail=detail~=false,rows={row},selected=4096}
        end
    """)
    return lua


def client(vm):
    vm.execute((BASE / "client/AKRDevTools/NpcDebug.lua").read_text())
    vm.execute(
        "AKRNpcDebug.setEnabled(true); accept=handlers['OnServerCommand:AKRDevTools.npcDebug']"
    )


def test_overlay_multiple_preparations_input_passthrough_and_bound(vm):
    client(vm)
    vm.execute("""
      accept('AKRDevTools','npcDebugSnapshot',snapshot(1));local d=AKRNpcDebug
      assert(#d.details.future==3 and d.overlay.mouse==false and d.overlay.keys==false)
      d.overlay:render();assert(#draws>0 and d.drawn<=512)
      local bright,dim=false,false;for _,line in ipairs(draws)do bright=bright or line.a==1;dim=dim or line.a<1 end
      assert(bright and dim)
      local before=draws[1].y;draws={};zoom=2;d.overlay:render();assert(draws[1].y~=before)
      d.setEnabled(false);d.setEnabled(true);assert(panels==2)
    """)


def test_stale_identity_epoch_malformed_and_expiry(vm):
    client(vm)
    vm.execute("""
      accept('AKRDevTools','npcDebugSnapshot',snapshot(2))
      accept('AKRDevTools','npcDebugSnapshot',snapshot(1,'old'));assert(AKRNpcDebug.details.action=='out')
      local malformed=snapshot(3);malformed.rows[1].route[1].x=0/0
      accept('AKRDevTools','npcDebugSnapshot',malformed);assert(AKRNpcDebug.sequence==2)
      accept('AKRDevTools','npcDebugSnapshot',snapshot(3,'return',false));assert(AKRNpcDebug.details==nil)
      local new=snapshot(4);new.epoch='new';new.rows[1].generation=2
      accept('AKRDevTools','npcDebugSnapshot',new);assert(AKRNpcDebug.details.generation==2)
      now=4000;draws={};AKRNpcDebug.overlay:render();assert(#draws==0)
      handlers['OnTick:AKRDevTools.npcDebugHeartbeat']();assert(#AKRNpcDebug.rows==0)
    """)


def test_distinct_colors_and_removed_selected_actor(vm):
    client(vm)
    vm.execute("""
      local s=snapshot(1)
      for i=2,4 do local r=snapshot(1).rows[1];r.id='npc'..i;r.actor=4095+i;s.rows[i]=r end
      accept('AKRDevTools','npcDebugSnapshot',s)
      local used={};for _,r in ipairs(s.rows)do local c=AKRNpcDebug.colors[r.id];assert(not used[c]);used[c]=true end
      local empty=snapshot(2);empty.rows={};accept("AKRDevTools","npcDebugSnapshot",empty);assert(AKRNpcDebug.details==nil)
    """)


def test_server_no_subscriber_work_permissions_rate_and_expiry(vm):
    vm.execute("""
      captures=0;AKRRuntime={epoch='e',npcDebug=function(selected)captures=captures+1;return {} end}
    """)
    vm.execute((BASE / "server/AKRDevTools/NpcDebug.lua").read_text())
    vm.execute("""
      tick=handlers['OnTick:AKRDevTools.npcDebugSnapshot']
      sub=handlers['OnClientCommand:AKRDevTools.npcDebugSubscribe']
      tick();assert(captures==0)
      p.access='none';sub('AKRDevTools','npcDebugSubscribe',p,{enabled=true,selected=4096});tick();assert(captures==0)
      p.access='admin';sub('AKRDevTools','npcDebugSubscribe',p,{enabled=true,selected=4096});tick();assert(captures==1)
      now=1100;sub('AKRDevTools','npcDebugSubscribe',p,{enabled=true,selected=4096});tick();assert(captures==1)
      now=1250;tick();assert(captures==2)
      sub('AKRDevTools','npcDebugSubscribe',p,{enabled=false});now=1600;tick();assert(captures==2)
      sub('AKRDevTools','npcDebugSubscribe',p,{enabled=true});now=5000;tick();assert(captures==2)
    """)


def test_revision_invalidation_and_nonfinite_sequence(vm):
    client(vm)
    vm.execute("""
      local first=snapshot(1);first.rows[1].revision=7;first.rows[1].geometry=3;first.rows[1].planRevision=2
      accept('AKRDevTools','npcDebugSnapshot',first);assert(AKRNpcDebug.details)
      local update=snapshot(2,nil,false);update.rows[1].revision=7;update.rows[1].geometry=4;update.rows[1].planRevision=2
      accept('AKRDevTools','npcDebugSnapshot',update);assert(AKRNpcDebug.details==nil)
      local bad=snapshot(3);bad.sequence=0/0
      accept('AKRDevTools','npcDebugSnapshot',bad);assert(AKRNpcDebug.sequence==2)
      bad.sequence=math.huge
      accept('AKRDevTools','npcDebugSnapshot',bad);assert(AKRNpcDebug.sequence==2)
      bad.sequence=3;bad.rows[1].generation=1.5
      accept('AKRDevTools','npcDebugSnapshot',bad);assert(AKRNpcDebug.sequence==2)
    """)
