// gamevip 内置玩家：服务端启动时连入1个NPC防没人休眠/回收
#include <a_samp>
public OnFilterScriptInit()
{
    ConnectNPC("gamevip_bot", "gamevip_npc");
    return 1;
}
public OnPlayerConnect(playerid)
{
    if(IsPlayerNPC(playerid)) SpawnPlayer(playerid);
    return 1;
}
