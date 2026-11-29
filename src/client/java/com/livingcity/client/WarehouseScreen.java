package com.livingcity.client;

import com.livingcity.warehouse.WarehouseScreenHandler;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

public final class WarehouseScreen extends HandledScreen<WarehouseScreenHandler> {
    private static final Identifier TEXTURE=new Identifier("minecraft","textures/gui/container/generic_54.png");
    public WarehouseScreen(WarehouseScreenHandler handler,PlayerInventory player,Text title){super(handler,player,title);backgroundHeight=222;playerInventoryTitleY=128;}
    @Override protected void init(){
        super.init();
        addDrawableChild(ButtonWidget.builder(Text.literal("上一页"),b->client.interactionManager.clickButton(handler.syncId,0)).dimensions(x,y-23,55,20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("下一页"),b->client.interactionManager.clickButton(handler.syncId,1)).dimensions(x+121,y-23,55,20).build());
    }
    @Override protected void drawBackground(DrawContext context,float delta,int mouseX,int mouseY){
        context.drawTexture(TEXTURE,x,y,0,0,backgroundWidth,125);
        context.drawTexture(TEXTURE,x,y+125,0,126,backgroundWidth,96);
        context.drawCenteredTextWithShadow(textRenderer,Text.literal((handler.pageNumber()+1)+" / "+handler.pages()),x+88,y-17,0xfff7e5c7);
    }
    @Override public void render(DrawContext context,int mouseX,int mouseY,float delta){renderBackground(context);super.render(context,mouseX,mouseY,delta);drawMouseoverTooltip(context,mouseX,mouseY);}
}
