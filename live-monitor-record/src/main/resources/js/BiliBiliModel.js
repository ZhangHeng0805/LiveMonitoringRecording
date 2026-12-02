function createLivingBiliInfoGridItems(room) {
    const gift = Number(room.giftCount || 0);
    return `<div class="lml-info-item">
                <i class="fa fa-eye is-accent"></i>
                <span>当前在线: ${escapeHtml(room.onlineCount || 0)}</span>
            </div>
            <div class="lml-info-item">
                <i class="fa fa-line-chart is-accent"></i>
                <span>最高在线: ${escapeHtml(room.maxOnlineCount || 0)}</span>
            </div>
            <div class="lml-info-item">
                <i class="fa fa-heart is-like"></i>
                <span class="like-count">点赞数: ${escapeHtml(room.likeCount || 0)}</span>
            </div>
            ${gift > 0 ? `<div class="lml-info-item">
                <i class="fa fa-gift is-accent"></i>
                <span>礼物数: ${escapeHtml(gift)}</span>
            </div>` : ""}`;
}
