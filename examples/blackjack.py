import random

SUITS = ["♠", "♥", "♦", "♣"]
RANKS = ["2", "3", "4", "5", "6", "7", "8",
         "9", "10", "J", "Q", "K", "A"]

def create_deck():
    deck = [(rank, suit) for suit in SUITS for rank in RANKS]
    random.shuffle(deck)
    return deck

def hand_value(hand):
    total = 0
    aces = 0
    for rank, suit in hand:
        if rank in ["J", "Q", "K"]:
            total += 10
        elif rank == "A":
            total += 11
            aces += 1
        else:
            total += int(rank)
    while total > 21 and aces:
        total -= 10
        aces -= 1
    return total

def show_hand(name, hand, hidden=False):
    if hidden:
        print(f"{name}: {''.join(hand[0])} [??]")
    else:
        cards = " ".join(rank + suit for rank, suit in hand)
        print(f"{name}: {cards} ({hand_value(hand)})")

def play_round():
    deck = create_deck()
    player = [deck.pop(), deck.pop()]
    dealer = [deck.pop(), deck.pop()]

    print("\n" + "=" * 35)
    show_hand("Dealer", dealer, True)
    show_hand("Player", player)

    if hand_value(player) == 21 or hand_value(dealer) == 21:
        show_hand("Dealer", dealer)
        if hand_value(player) == hand_value(dealer):
            return "Push"
        return "Win" if hand_value(player) == 21 else "Loss"

    while hand_value(player) < 21:
        choice = input("\n[H]it or [S]tand: ").strip().lower()
        if choice in ["h", "hit"]:
            player.append(deck.pop())
            show_hand("Player", player)
        elif choice in ["s", "stand"]:
            break
        else:
            print("Invalid choice.")
            continue

    if hand_value(player) > 21:
        print("Bust! You exceeded 21.")
        return "Loss"

    print("\nDealer's turn:")
    show_hand("Dealer", dealer)

    while hand_value(dealer) < 17:
        dealer.append(deck.pop())
        show_hand("Dealer", dealer)

    p, d = hand_value(player), hand_value(dealer)

    if d > 21:
        print("Dealer busts!")
        return "Win"
    if p > d:
        return "Win"
    if p < d:
        return "Loss"
    return "Push"

def main():
    print("♠ ♥ BLACKJACK 21 ♦ ♣")
    scores = {"Win": 0, "Loss": 0, "Push": 0}

    while True:
        result = play_round()
        scores[result] += 1
        print(f"\nResult: {result.upper()}")
        print(f"Wins: {scores['Win']} | Losses: {scores['Loss']}")
        print(f"Draws: {scores['Push']}")

        if input("\nPlay again? [Y/N]: ").lower().strip() != "y":
            break

    print("\nThanks for playing!")

if __name__ == "__main__":
    main()
