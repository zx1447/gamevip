// gamevip 内置玩家 NPC 脚本：挂机保活，不动不说话
#include <a_npc>
main() {}
public OnNPCConnect(myplayerid) { SetTimer("KeepAlive", 60000, true); }
forward KeepAlive();
public KeepAlive() { /* 心跳保活 */ }
